package com.fadil.obdhud.assistant

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import com.fadil.obdhud.data.PrefsManager
import com.fadil.obdhud.obd.FytSyuCanbusBridge
import com.fadil.obdhud.service.OxproAccessibilityService
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Bộ điều khiển & mở ứng dụng thông minh dành riêng cho màn hình Android ô tô (OXPRO X360 / FYT UIS7862):
 * - Mở Camera 360 (tự dò các gói AVM/360 của FYT/OXPRO + ghi nhớ gói đã khớp + gửi broadcast fallback).
 * - Mở Camera hành trình (DVR/ADAS), Radio FM, CarPlay/ZLink/Android Auto.
 * - Mở bất kỳ ứng dụng nào đã cài trên màn hình bằng tên nói tiếng Việt/tiếng Anh (khớp mờ không dấu).
 * - Điều khiển nhanh: về màn hình chính, tăng/giảm độ sáng, mở cài đặt Wi-Fi/Bluetooth, gọi số điện thoại.
 * - Hẹn giờ đếm ngược / nhắc việc nhanh và Sổ ghi chú giọng nói offline trên xe.
 */
object CarAppLauncher {

    data class LaunchOutcome(
        val opened: Boolean,
        val appLabel: String = "",
        val suggestedApps: List<String> = emptyList()
    )

    private data class InstalledApp(
        val packageName: String,
        val label: String,
        val labelNorm: String
    )

    private val DIACRITICS_REGEX = Regex("""\p{InCombiningDiacriticalMarks}+""")
    private val NON_ALNUM_REGEX = Regex("""[^a-z0-9\s]""")
    private val MULTI_SPACE_REGEX = Regex("""\s+""")

    private val mainHandler = Handler(Looper.getMainLooper())
    private val activeTimerRunnables = mutableListOf<Runnable>()

    // Các gói Camera 360 phổ biến trên đầu Android ô tô FYT / SYU / UIS7862 / OXPRO / TS10
    private val CAM360_PACKAGES = listOf(
        "com.syu.avm",
        "com.syu.camera360",
        "com.syu.panorama",
        "com.syu.backcar",
        "com.syu.camera",
        "com.fyt.avm",
        "com.fyt.car360",
        "com.android.avm",
        "com.baony.avm",
        "com.hz.avm",
        "com.tw.avm",
        "com.tw.car360",
        "com.tw.camera",
        "com.ts.avm",
        "com.ts.backcar",
        "com.ts.MainUI",
        "com.car.avm",
        "com.oxpro.avm",
        "com.oxpro.cam360",
        "com.junsun.avm",
        "com.xyauto.avm",
        "com.xyauto.camera360",
        "com.autochips.avm",
        "com.microntek.avm",
        "com.forfan.avm",
        "com.forfan.camera360",
        "com.szchoiceway.avm",
        "com.hct.avm",
        "com.jancar.avm",
        "com.dudu.avm",
        "com.zjinnova.avm",
        "com.qf.avm"
    )

    private val CAM360_BROADCASTS = listOf(
        "com.syu.avm.open",
        "com.syu.ms.action.AVM",
        "com.fyt.avm.open",
        "com.fyt.action.OPEN_AVM",
        "com.android.avm.open",
        "android.intent.action.OPEN_360",
        "com.xyauto.avm.open",
        "com.xyauto.action.OPEN_360",
        "com.ts.MainUI.AVM",
        "com.forfan.action.OPEN_AVM",
        "com.tw.action.AVM"
    )

    // Các gói Camera hành trình (DVR / ADAS) phổ biến
    private val DASHCAM_PACKAGES = listOf(
        "com.syu.dvr",
        "com.fyt.dvr",
        "com.car.dvr",
        "com.hd.dvr",
        "com.adas.dvr",
        "vn.vietmap.rec",
        "com.dvr",
        "com.autochips.dvr",
        "com.tw.dvr",
        "com.xyauto.dvr",
        "com.ankai.cardvr",
        "com.ligo.dvr"
    )

    // Các gói Radio FM trên đầu Android ô tô
    private val RADIO_PACKAGES = listOf(
        "com.syu.radio",
        "com.fyt.radio",
        "com.android.fmradio",
        "com.ts.radio",
        "com.tw.radio",
        "com.microntek.radio",
        "com.xyauto.radio"
    )

    // Các gói CarPlay / Android Auto (ZLink / CarLink / TLink / SpeedPlay)
    private val CARPLAY_PACKAGES = listOf(
        "com.zjinnova.zlink",
        "com.zjinnova.zlink5",
        "com.carlinkit.autokit",
        "com.suding.speedplay",
        "com.syu.carlink",
        "com.tlink",
        "com.carletter.car"
    )

    // Từ điển ánh xạ tên gọi phổ biến tiếng Việt -> danh sách package ưu tiên
    private val APP_ALIAS_PACKAGES: List<Pair<List<String>, List<String>>> = listOf(
        listOf("zalo", "da lo") to listOf("com.zing.zalo"),
        listOf("facebook", "phay buc", "phây búc", "fb") to listOf("com.facebook.katana", "com.facebook.lite"),
        listOf("messenger", "tin nhan facebook") to listOf("com.facebook.orca"),
        listOf("tiktok", "tic toc", "tíc tóc") to listOf("com.ss.android.ugc.trill", "com.zhiliaoapp.musically"),
        listOf("vtvgo", "vtv go", "tivi", "ti vi", "xem tivi") to listOf("com.vtv.vtvgo", "com.fptplay.activity", "com.vieon.android"),
        listOf("fpt play", "fpt") to listOf("com.fptplay.activity"),
        listOf("vieon", "vi on") to listOf("com.vieon.android"),
        listOf("netflix", "net flix") to listOf("com.netflix.mediaclient"),
        listOf("chrome", "trinh duyet", "web") to listOf("com.android.chrome", "org.mozilla.firefox"),
        listOf("telegram", "te le gram") to listOf("org.telegram.messenger"),
        listOf("gmail", "thu dien tu", "mail") to listOf("com.google.android.gm"),
        listOf("google maps", "google map", "ban do google") to listOf("com.google.android.apps.maps"),
        listOf("vietmap", "vietmap live", "viet map") to listOf("vn.vietmap.live", "vn.vietmap.s2", "vn.vietmap.s1"),
        listOf("zing mp3", "zing", "dinh mp3", "rinh mp3", "zinh mp3") to listOf("com.zing.mp3", "com.vng.zingmp3", "vn.zing.mp3"),
        listOf("spotify") to listOf("com.spotify.music"),
        listOf("youtube", "du tup") to listOf(
            "app.revanced.android.youtube",
            "com.vanced.android.youtube",
            "com.google.android.youtube",
            "com.liskovsoft.smarttubetv.beta",
            "com.teamsmart.videomanager.tv"
        ),
        listOf("ch play", "cua hang play", "play store") to listOf("com.android.vending"),
        listOf("navitel", "na vi teo") to listOf("com.navitel"),
        listOf("gofa", "go fa", "go pha") to listOf("vn.gofa.app", "com.gofa.app", "com.gofa.map"),
        listOf("radio", "fm", "dai fm", "vov", "vov giao thong") to listOf("com.syu.radio", "com.ts.MainUI", "com.qf.radio", "com.android.fmradio"),
        listOf("nhac bluetooth", "bluetooth music", "bt music") to listOf("com.syu.bt", "com.syu.btav", "com.android.bluetooth"),
        listOf("cai dat", "setting", "settings", "thiet lap") to listOf("com.android.settings", "com.syu.settings"),
        listOf("quan ly tep", "file manager", "quan ly file") to listOf("com.android.documentsui", "com.google.android.apps.nbu.files", "com.estrongs.android.pop"),
        listOf("thu vien anh", "bo suu tap", "gallery", "xem anh") to listOf("com.google.android.apps.photos", "com.android.gallery3d"),
        listOf("vneid", "dinh danh dien tu") to listOf("com.vnid"),
        listOf("epass", "vetc", "thu phi khong dung") to listOf("com.viettel.etc.epass", "com.vetc.customer")
    )

    @Volatile
    private var lastCamera360OpenMs: Long = 0L

    private fun markCamera360Opened() {
        lastCamera360OpenMs = System.currentTimeMillis()
    }

    fun openCamera360(context: Context): LaunchOutcome {
        val prefs = PrefsManager(context)
        val savedPkg = prefs.cam360Package
        if (savedPkg.isNotBlank() && launchPackage(context, savedPkg)) {
            markCamera360Opened()
            return LaunchOutcome(true, "Camera 360")
        }

        for (pkg in CAM360_PACKAGES) {
            if (launchPackage(context, pkg)) {
                prefs.cam360Package = pkg
                markCamera360Opened()
                return LaunchOutcome(true, "Camera 360")
            }
        }

        val selfPkg = context.packageName
        // Tầng 3: Quét toàn bộ app có icon trên màn hình (loại trừ app HUD của chính mình và app bảo mật/dọn rác)
        val installed = listLauncherApps(context).filter { it.packageName != selfPkg }
        val matched = installed.firstOrNull { app ->
            val pkgLow = app.packageName.lowercase(Locale.ROOT)
            val isUnrelated = pkgLow.contains("security") || pkgLow.contains("clean") || pkgLow.contains("qihoo")
            !isUnrelated && (
                app.labelNorm.contains("360") ||
                app.labelNorm.contains("avm") ||
                app.labelNorm.contains("toan canh") ||
                app.labelNorm.contains("panorama") ||
                app.labelNorm.contains("panoramic") ||
                app.labelNorm.contains("surround") ||
                app.labelNorm.contains("birdview") ||
                app.labelNorm.contains("xung quanh") ||
                app.labelNorm.contains("3d view") ||
                pkgLow.contains("avm") ||
                pkgLow.contains("cam360") ||
                pkgLow.contains("camera360") ||
                pkgLow.contains("car360") ||
                pkgLow.contains("panoram") ||
                pkgLow.contains("surround") ||
                pkgLow.contains("backcar") ||
                pkgLow.contains("360")
            )
        }
        if (matched != null && launchPackage(context, matched.packageName)) {
            prefs.cam360Package = matched.packageName
            markCamera360Opened()
            return LaunchOutcome(true, matched.label.ifBlank { "Camera 360" })
        }

        // Tầng 4: Quét TẤT CẢ gói hệ thống đã cài (kể cả app Camera 360 ẩn icon trên màn OXPRO / Topway / FYT)
        val pm = context.packageManager
        val allSysApps = runCatching { pm.getInstalledApplications(0) }.getOrDefault(emptyList())
        val sysCandidate = allSysApps.firstOrNull { ai ->
            val p = ai.packageName.lowercase(Locale.ROOT)
            val label = runCatching { foldVi(pm.getApplicationLabel(ai).toString()) }.getOrDefault("")
            ai.packageName != selfPkg &&
                !p.contains("security") && !p.contains("qihoo") &&
                (
                    p.contains("avm") || p.contains("cam360") || p.contains("camera360") ||
                    p.contains("car360") || p.contains("360cam") || p.contains("360view") ||
                    p.contains("panoram") || p.contains("surround") || p.contains("backcar") ||
                    label.contains("360") || label.contains("toan canh") || label.contains("avm")
                )
        }
        if (sysCandidate != null && launchPackageOrFirstActivity(context, sysCandidate.packageName)) {
            prefs.cam360Package = sysCandidate.packageName
            markCamera360Opened()
            val lbl = runCatching { pm.getApplicationLabel(sysCandidate).toString() }.getOrDefault("Camera 360")
            return LaunchOutcome(true, lbl.ifBlank { "Camera 360" })
        }

        // Tầng 5: Dự phòng app F-Cam / Aux / Car Camera trên màn Android nếu OEM đặt tên ngắn
        val camFallback = installed.firstOrNull { app ->
            app.labelNorm == "camera" || app.labelNorm == "may anh" ||
                app.labelNorm.contains("f-cam") || app.labelNorm.contains("fcam") ||
                app.labelNorm.contains("car camera") || app.labelNorm == "aux"
        }
        if (camFallback != null && launchPackage(context, camFallback.packageName)) {
            return LaunchOutcome(true, camFallback.label.ifBlank { "Camera" })
        }

        // Tầng 6: Fallback broadcast chuẩn đầu Android FYT / SYU / Topway / XYAuto
        for (action in CAM360_BROADCASTS) {
            runCatching {
                context.sendBroadcast(Intent(action))
            }
        }
        return LaunchOutcome(false, "")
    }

    fun openDashcam(context: Context): LaunchOutcome {
        for (pkg in DASHCAM_PACKAGES) {
            if (launchPackage(context, pkg)) {
                return LaunchOutcome(true, "Camera hành trình")
            }
        }
        val installed = listLauncherApps(context)
        val matched = installed.firstOrNull { app ->
            val pkgLow = app.packageName.lowercase(Locale.ROOT)
            app.labelNorm.contains("hanh trinh") ||
                app.labelNorm.contains("dvr") ||
                app.labelNorm.contains("dashcam") ||
                app.labelNorm.contains("adas") ||
                pkgLow.contains("dvr") ||
                pkgLow.contains("dashcam")
        }
        if (matched != null && launchPackage(context, matched.packageName)) {
            return LaunchOutcome(true, matched.label.ifBlank { "Camera hành trình" })
        }
        return LaunchOutcome(false)
    }

    fun openRadio(context: Context): LaunchOutcome {
        for (pkg in RADIO_PACKAGES) {
            if (launchPackage(context, pkg)) return LaunchOutcome(true, "Radio FM")
        }
        val installed = listLauncherApps(context)
        val matched = installed.firstOrNull { app ->
            app.labelNorm.contains("radio") || app.labelNorm == "fm" || app.labelNorm.startsWith("fm ")
        }
        if (matched != null && launchPackage(context, matched.packageName)) {
            return LaunchOutcome(true, matched.label.ifBlank { "Radio" })
        }
        return LaunchOutcome(false)
    }

    fun openCarPlay(context: Context): LaunchOutcome {
        for (pkg in CARPLAY_PACKAGES) {
            if (launchPackage(context, pkg)) return LaunchOutcome(true, "CarPlay / Android Auto")
        }
        val installed = listLauncherApps(context)
        val matched = installed.firstOrNull { app ->
            listOf("zlink", "carlink", "carplay", "tlink", "speedplay", "autokit", "android auto").any {
                app.labelNorm.contains(it) || app.packageName.lowercase(Locale.ROOT).contains(it)
            }
        }
        if (matched != null && launchPackage(context, matched.packageName)) {
            return LaunchOutcome(true, matched.label)
        }
        return LaunchOutcome(false)
    }

    fun openAppBySpokenName(context: Context, spokenNameRaw: String): LaunchOutcome {
        val norm = foldVi(spokenNameRaw)
        if (norm.length < 2) return LaunchOutcome(false)

        // 1. Phím tắt hệ thống
        when {
            norm in setOf("cai dat", "setting", "settings", "thiet lap") -> {
                val ok = startSafe(context, Intent(Settings.ACTION_SETTINGS))
                return LaunchOutcome(ok, "Cài đặt")
            }
            norm.contains("wifi") || norm.contains("wi fi") -> {
                val ok = startSafe(context, Intent(Settings.ACTION_WIFI_SETTINGS))
                return LaunchOutcome(ok, "Cài đặt Wi-Fi")
            }
            norm.contains("bluetooth") || norm.contains("blu tut") -> {
                val ok = startSafe(context, Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                return LaunchOutcome(ok, "Cài đặt Bluetooth")
            }
            norm.contains("dien thoai") || norm.contains("danh ba") || norm.contains("goi dien") -> {
                val ok = startSafe(context, Intent(Intent.ACTION_DIAL))
                return LaunchOutcome(ok, "Điện thoại")
            }
            norm.contains("man hinh chinh") || norm.contains("trang chu") -> {
                return LaunchOutcome(goHome(context), "Màn hình chính")
            }
            norm.contains("radio") || norm == "fm" || norm.contains("dai fm") -> {
                return openRadio(context)
            }
            norm.contains("carplay") || norm.contains("zlink") || norm.contains("carlink") || norm.contains("android auto") -> {
                return openCarPlay(context)
            }
        }

        // 2. Bảng ánh xạ tên ứng dụng quen thuộc
        for ((aliases, pkgs) in APP_ALIAS_PACKAGES) {
            if (aliases.any { norm == it || norm.contains(it) }) {
                for (pkg in pkgs) {
                    if (launchPackage(context, pkg)) {
                        return LaunchOutcome(true, spokenNameRaw.trim())
                    }
                }
            }
        }

        // 3. Khớp mờ nâng cao (Levenshtein + tách từ + tên gói) trên toàn bộ ứng dụng hiện có trên màn hình
        val installed = listLauncherApps(context).filter { it.packageName != context.packageName && it.labelNorm.isNotBlank() }
        val scored = installed.map { app -> app to scoreAppNameMatch(norm, app) }
            .sortedByDescending { it.second }

        val topMatch = scored.firstOrNull()
        if (topMatch != null && topMatch.second >= 50 && launchPackageOrFirstActivity(context, topMatch.first.packageName)) {
            return LaunchOutcome(true, topMatch.first.label)
        }

        // Không đủ chắc để tự mở -> trả về tối đa 3 ứng dụng có tên gần giống nhất để trợ lý hỏi lại tự nhiên
        val suggestions = scored
            .filter { it.second >= 22 }
            .take(3)
            .map { it.first.label }
            .distinct()
        return LaunchOutcome(false, "", suggestions)
    }

    /**
     * Về màn hình chính giống hệt ấn nút Home vật lý/hệ thống:
     * Ưu tiên 1: GLOBAL_ACTION_HOME qua OxproAccessibilityService (100% như bấm nút Home trên đầu OXPRO).
     * Ưu tiên 2: Intent CATEGORY_HOME dự phòng nếu chưa bật Trợ năng.
     */
    private val goHomeSeq = AtomicLong(0L)
    @Volatile
    private var cachedHomePkgName: String? = null
    @Volatile
    private var cachedHomePkgAtMs: Long = 0L

    private fun resolveHomePackageCached(appCtx: Context): String? {
        val now = System.currentTimeMillis()
        val cur = cachedHomePkgName
        if (cur != null && now - cachedHomePkgAtMs < 300_000L) return cur
        val resolved = runCatching {
            appCtx.packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)?.activityInfo?.packageName
        }.getOrNull()
        cachedHomePkgName = resolved
        cachedHomePkgAtMs = now
        return resolved
    }

    private fun launchHomeIntentExplicit(appCtx: Context): Boolean {
        // Chỉ gửi 1 Intent CATEGORY_HOME mượt (không CLEAR_TOP để tránh nháy/tải lại widget trang chủ OXPRO)
        val homeIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        }
        if (startSafe(appCtx, homeIntent)) return true
        val homePkg = resolveHomePackageCached(appCtx)
        if (!homePkg.isNullOrBlank() && homePkg != "android" && homePkg != appCtx.packageName) {
            val explicitLauncher = appCtx.packageManager.getLaunchIntentForPackage(homePkg)
            if (explicitLauncher != null) {
                explicitLauncher.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                return startSafe(appCtx, explicitLauncher)
            }
        }
        return false
    }

    private fun isHomeOrLauncherPkg(appCtx: Context, pkg: String): Boolean {
        if (pkg.isBlank()) return false
        val low = pkg.lowercase(Locale.ROOT)
        if (
            low.contains("launcher") ||
            low.contains("carui") ||
            low.contains("car.ui") ||
            low == "com.syu.car" ||
            low == "com.ts.mainui"
        ) return true
        return pkg == resolveHomePackageCached(appCtx)
    }

    fun goHome(context: Context): Boolean {
        cancelPendingOpenVerify()
        val seq = goHomeSeq.incrementAndGet()
        val appCtx = context.applicationContext
        val acc = OxproAccessibilityService.instance

        val beforePkg = acc?.getLiveActiveWindowPackage().orEmpty()
        val beforeLow = beforePkg.lowercase(Locale.ROOT)
        val cam360Active = (System.currentTimeMillis() - lastCamera360OpenMs < 15 * 60_000L) ||
            (acc?.hasAnyCamera360Window() == true) ||
            beforeLow.contains("avm") || beforeLow.contains("cam360") || beforeLow.contains("camera360") ||
            beforeLow.contains("car360") || beforeLow.contains("backcar") || beforeLow.contains("360")

        val homePkg = resolveHomePackageCached(appCtx)

        // Tầng 1: Nếu đang mở Camera 360 trên OXPRO/FYT -> thoát lớp phủ 360 bằng Back + Broadcast đóng AVM + IPC MCU trước khi về Home!
        if (cam360Active) {
            FytSyuCanbusBridge.exitCamera360Ipc()
            for (action in listOf(
                "com.syu.avm.close", "com.syu.avm.exit", "com.syu.camera360.close",
                "com.syu.camera360.exit", "com.fyt.avm.close", "com.ts.MainUI.BACK",
                "com.syu.ms.home", "com.fyt.home", "com.ts.MainUI.HOME"
            )) {
                runCatching { appCtx.sendBroadcast(Intent(action)) }
            }
            acc?.performBackAction()
            mainHandler.postDelayed({
                if (goHomeSeq.get() != seq) return@postDelayed
                val curAcc = OxproAccessibilityService.instance
                curAcc?.performHomeAction()
                if (curAcc?.launchHomeFromAccessibility(homePkg) != true) {
                    launchHomeIntentExplicit(appCtx)
                }
            }, 180L)
            mainHandler.postDelayed({
                if (goHomeSeq.get() != seq) return@postDelayed
                val curAcc = OxproAccessibilityService.instance
                if (curAcc?.hasAnyCamera360Window() == true) {
                    if (!curAcc.clickCamera360ExitButton()) {
                        curAcc.performBackAction()
                    }
                    mainHandler.postDelayed({
                        if (goHomeSeq.get() != seq) return@postDelayed
                        val a2 = OxproAccessibilityService.instance
                        a2?.performHomeAction()
                        if (a2?.launchHomeFromAccessibility(homePkg) != true) {
                            launchHomeIntentExplicit(appCtx)
                        }
                    }, 180L)
                }
                lastCamera360OpenMs = 0L
            }, 560L)
            return true
        }

        // Luôn thực thi ĐỒNG THỜI GLOBAL_ACTION_HOME + khởi chạy CATEGORY_HOME trực tiếp từ AccessibilityService (không bị Android 10-14 chặn BAL) + broadcast FYT/OXPRO!
        acc?.performHomeAction()
        val accLaunched = acc?.launchHomeFromAccessibility(homePkg) == true
        if (!accLaunched) {
            launchHomeIntentExplicit(appCtx)
        }
        for (action in listOf("com.syu.avm.close", "com.fyt.avm.close", "com.syu.ms.home", "com.fyt.home", "com.ts.MainUI.HOME", "com.xyauto.home")) {
            runCatching { appCtx.sendBroadcast(Intent(action)) }
        }

        // Tầng 2 (420ms): Nếu vẫn đang kẹt trong YouTube / Cài đặt / app toàn màn hình -> bấm thẳng nút Home ảo trên thanh OXPRO + gọi lại Intent Home
        mainHandler.postDelayed({
            if (goHomeSeq.get() != seq) return@postDelayed
            val curAcc = OxproAccessibilityService.instance
            val live1 = curAcc?.getLiveActiveWindowPackage().orEmpty()
            if (live1.isBlank() || !isHomeOrLauncherPkg(appCtx, live1)) {
                curAcc?.clickSystemHomeButton()
                curAcc?.performHomeAction()
                if (curAcc?.launchHomeFromAccessibility(homePkg) != true) {
                    launchHomeIntentExplicit(appCtx)
                }
            }
        }, 420L)

        // Tầng 3 (880ms): Dự phòng cuối nếu app vẫn bám màn -> Back 1 nhịp rồi Home
        mainHandler.postDelayed({
            if (goHomeSeq.get() != seq) return@postDelayed
            val curAcc = OxproAccessibilityService.instance ?: return@postDelayed
            val live2 = curAcc.getLiveActiveWindowPackage()
            if (live2.isNotBlank() && !isHomeOrLauncherPkg(appCtx, live2)) {
                curAcc.performBackAction()
                mainHandler.postDelayed({
                    if (goHomeSeq.get() != seq) return@postDelayed
                    curAcc.performHomeAction()
                    curAcc.launchHomeFromAccessibility(homePkg)
                }, 180L)
            }
        }, 880L)

        return true
    }

    fun openDialer(context: Context, rawDigits: String): Boolean {
        val clean = rawDigits.filter { it.isDigit() || it == '+' }
        if (clean.length < 3) return false
        val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$clean")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return startSafe(context, intent)
    }

    /**
     * Điều chỉnh độ sáng màn hình (trả về thông báo phản hồi tự nhiên).
     */
    fun adjustScreenBrightness(context: Context, increase: Boolean): String {
        return runCatching {
            if (!Settings.System.canWrite(context)) {
                return "Để em chỉnh độ sáng màn hình bằng giọng nói được, cấp giúp em quyền Thay đổi cài đặt hệ thống trong Cài đặt Android nhé!"
            }
            Settings.System.putInt(
                context.contentResolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            )
            val current = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 140)
            val next = (if (increase) current + 55 else current - 55).coerceIn(25, 255)
            Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, next)
            val pct = (next * 100 / 255).coerceIn(10, 100)
            if (increase) "Đã tăng độ sáng màn hình lên khoảng $pct phần trăm."
            else "Đã giảm độ sáng màn hình xuống khoảng $pct phần trăm."
        }.getOrElse {
            "Đầu màn hình chưa cho phép ứng dụng chỉnh độ sáng tự động ạ."
        }
    }

    /**
     * Hẹn giờ đếm ngược / nhắc việc nhanh bằng giọng nói trên xe (100% offline).
     */
    fun scheduleVoiceTimer(
        delayMs: Long,
        labelText: String,
        driverName: String,
        onRing: (String) -> Unit
    ) {
        val runnable = Runnable {
            val reminderMsg = if (labelText.isNotBlank()) {
                "Đã đến giờ hẹn rồi $driverName ơi: nhớ $labelText nhé!"
            } else {
                "Đã hết thời gian hẹn giờ rồi $driverName ơi!"
            }
            onRing(reminderMsg)
        }
        synchronized(activeTimerRunnables) {
            activeTimerRunnables.add(runnable)
        }
        mainHandler.postDelayed(runnable, delayMs)
    }

    fun cancelAllVoiceTimers(): Int {
        synchronized(activeTimerRunnables) {
            val count = activeTimerRunnables.size
            for (r in activeTimerRunnables) {
                mainHandler.removeCallbacks(r)
            }
            activeTimerRunnables.clear()
            return count
        }
    }

    /**
     * Sổ ghi chú nhanh bằng giọng nói (lưu bền vững trong PrefsManager, tối đa 20 ghi chú gần nhất).
     */
    fun addVoiceNote(context: Context, noteText: String) {
        val clean = noteText.trim()
        if (clean.isBlank()) return
        val prefs = PrefsManager(context)
        val arr = runCatching { JSONArray(prefs.voiceNotesJson) }.getOrDefault(JSONArray())
        val item = JSONObject().apply {
            put("text", clean)
            put("time", SimpleDateFormat("HH:mm dd/MM", Locale.getDefault()).format(Date()))
        }
        val next = JSONArray()
        next.put(item)
        for (i in 0 until minOf(arr.length(), 19)) {
            next.put(arr.getJSONObject(i))
        }
        prefs.voiceNotesJson = next.toString()
    }

    fun readVoiceNotesSummary(context: Context, driverName: String): String {
        val prefs = PrefsManager(context)
        val arr = runCatching { JSONArray(prefs.voiceNotesJson) }.getOrDefault(JSONArray())
        if (arr.length() == 0) {
            return "Hiện chưa có ghi chú nào được lưu $driverName ạ. Khi cần nhớ gì dọc đường, $driverName cứ nói ghi chú kèm nội dung nhé."
        }
        val count = minOf(arr.length(), 3)
        val items = mutableListOf<String>()
        for (i in 0 until count) {
            val obj = arr.optJSONObject(i) ?: continue
            val text = obj.optString("text", "").trim()
            val time = obj.optString("time", "").trim()
            if (text.isNotBlank()) {
                items.add(if (time.isNotBlank()) "$text (lúc $time)" else text)
            }
        }
        val extra = if (arr.length() > 3) " và còn ${arr.length() - 3} ghi chú cũ hơn" else ""
        return "Ghi chú gần nhất của $driverName gồm: ${items.joinToString("; ")}$extra ạ."
    }

    fun clearVoiceNotes(context: Context): Int {
        val prefs = PrefsManager(context)
        val arr = runCatching { JSONArray(prefs.voiceNotesJson) }.getOrDefault(JSONArray())
        val n = arr.length()
        prefs.voiceNotesJson = "[]"
        return n
    }

    /**
     * Lấy danh sách rút gọn tên các ứng dụng đang cài trên màn hình (tối đa [limit] app)
     * để bơm vào ngữ cảnh AI giúp AI chọn đúng tên ứng dụng gần nhất.
     */
    fun getCompactInstalledAppList(context: Context, limit: Int = 28): String {
        val selfPkg = context.packageName
        return listLauncherApps(context)
            .filter { it.packageName != selfPkg && it.label.isNotBlank() }
            .map { it.label }
            .distinct()
            .take(limit)
            .joinToString(", ")
    }

    private fun scoreAppNameMatch(queryNorm: String, app: InstalledApp): Int {
        val lbl = app.labelNorm
        val qCompact = queryNorm.replace(" ", "")
        val lCompact = lbl.replace(" ", "")
        val pkgTail = app.packageName.substringAfterLast('.').lowercase(Locale.ROOT)

        if (lbl == queryNorm || lCompact == qCompact) return 100
        if (lbl.startsWith(queryNorm) || lCompact.startsWith(qCompact)) return 88
        if (lbl.contains(queryNorm) || (qCompact.length >= 3 && lCompact.contains(qCompact))) return 76
        if (queryNorm.contains(lbl) && lbl.length >= 3) return 68
        if (qCompact.length >= 3 && pkgTail.contains(qCompact)) return 64

        val qTokens = queryNorm.split(' ').filter { it.length >= 2 }
        val aTokens = lbl.split(' ').filter { it.length >= 2 }
        var tokenScore = 0
        if (qTokens.isNotEmpty() && aTokens.isNotEmpty()) {
            var matchedCount = 0
            for (qt in qTokens) {
                val hit = aTokens.any { at ->
                    at == qt || at.startsWith(qt) || qt.startsWith(at) ||
                        (qt.length >= 3 && at.length >= 3 && levenshteinDistance(qt, at) <= 1)
                }
                if (hit) matchedCount++
            }
            if (matchedCount > 0) {
                val ratio = matchedCount.toDouble() / qTokens.size.toDouble()
                tokenScore = (matchedCount * 22 + (ratio * 35).toInt()).coerceAtMost(85)
            }
        }

        val maxLen = maxOf(qCompact.length, lCompact.length).coerceAtLeast(1)
        val dist = levenshteinDistance(qCompact, lCompact)
        val simScore = (((maxLen - dist).toDouble() / maxLen.toDouble()) * 82.0).toInt().coerceAtLeast(0)
        return maxOf(tokenScore, simScore)
    }

    private fun levenshteinDistance(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        val prev = IntArray(b.length + 1) { it }
        val curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = minOf(curr[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost)
            }
            System.arraycopy(curr, 0, prev, 0, prev.size)
        }
        return prev[b.length]
    }

    @Volatile
    private var cachedLauncherApps: List<InstalledApp> = emptyList()
    @Volatile
    private var cachedLauncherAppsTimeMs: Long = 0L
    private val openVerifySeq = AtomicLong(0L)

    fun invalidateAppCache() {
        cachedLauncherAppsTimeMs = 0L
    }

    fun cancelPendingOpenVerify() {
        openVerifySeq.incrementAndGet()
    }

    private fun listLauncherApps(context: Context): List<InstalledApp> {
        val now = System.currentTimeMillis()
        val cached = cachedLauncherApps
        if (cached.isNotEmpty() && now - cachedLauncherAppsTimeMs < 60_000L) {
            return cached
        }
        val fresh = runCatching {
            val pm = context.packageManager
            val intent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
            resolved.mapNotNull { ri ->
                val pkg = ri.activityInfo?.packageName ?: return@mapNotNull null
                val label = ri.loadLabel(pm)?.toString()?.trim().orEmpty()
                InstalledApp(pkg, label, foldVi(label))
            }.distinctBy { it.packageName }
        }.getOrDefault(emptyList())
        if (fresh.isNotEmpty()) {
            cachedLauncherApps = fresh
            cachedLauncherAppsTimeMs = now
        }
        return fresh
    }

        private fun launchPackageOrFirstActivity(context: Context, packageName: String): Boolean {
        if (launchPackage(context, packageName)) return true
        return runCatching {
            val pm = context.packageManager
            val pkgInfo = pm.getPackageInfo(packageName, PackageManager.GET_ACTIVITIES)
            val act = pkgInfo.activities?.firstOrNull { it.exported && it.enabled } ?: return false
            val intent = Intent(Intent.ACTION_MAIN).apply {
                setClassName(packageName, act.name)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    private fun launchPackage(context: Context, pkg: String): Boolean {
        val launched = runCatching {
            val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: return false
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            context.startActivity(intent)
            true
        }.getOrDefault(false)
        if (launched) {
            scheduleOpenVerifyAndAdapt(context.applicationContext, pkg)
        }
        return launched
    }

    /**
     * Vòng lặp kiểm tra & tự đổi thao tác khi MỞ ứng dụng (Closed-Loop Adaptive Open):
     * - Sau 900ms kiểm tra xem màn hình thực sự đã chuyển sang [pkg] chưa (qua OxproAccessibilityService).
     * - Nếu chưa lên tiền cảnh -> tự đổi sang mở đích danh Activity launcher với cờ REORDER_TO_FRONT.
     * - Sau thêm 900ms nếu vẫn bị kẹt -> về Home gỡ lớp che rồi mở lại Activity chính (hoặc exported Activity đầu tiên).
     */
    private fun scheduleOpenVerifyAndAdapt(appCtx: Context, targetPkg: String) {
        if (!OxproAccessibilityService.isConnected) return
        val token = openVerifySeq.incrementAndGet()
        mainHandler.postDelayed({
            if (openVerifySeq.get() != token) return@postDelayed
            val fg1 = OxproAccessibilityService.currentForegroundPackage
            if (fg1 == targetPkg) return@postDelayed

            // Thích ứng bước 1: mở đích danh ComponentName launcher với REORDER_TO_FRONT + CLEAR_TOP
            val retriedExplicit = runCatching {
                val pm = appCtx.packageManager
                val q = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(targetPkg)
                val actInfo = pm.queryIntentActivities(q, 0).firstOrNull()?.activityInfo ?: return@runCatching false
                val explicit = Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                    setClassName(targetPkg, actInfo.name)
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                    )
                }
                appCtx.startActivity(explicit)
                true
            }.getOrDefault(false)

            if (!retriedExplicit) {
                launchFirstExportedActivityDirect(appCtx, targetPkg)
            }

            // Thích ứng bước 2: kiểm tra lại lần cuối sau 950ms; nếu vẫn bị kẹt màn hình -> về Home rồi mở lại
            mainHandler.postDelayed({
                if (openVerifySeq.get() != token) return@postDelayed
                val fg2 = OxproAccessibilityService.currentForegroundPackage
                if (fg2 == targetPkg) return@postDelayed
                OxproAccessibilityService.instance?.performHomeAction()
                mainHandler.postDelayed({
                    if (openVerifySeq.get() != token) return@postDelayed
                    val retryIntent = appCtx.packageManager.getLaunchIntentForPackage(targetPkg)
                    if (retryIntent != null) {
                        runCatching {
                            retryIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                            appCtx.startActivity(retryIntent)
                        }
                    } else {
                        launchFirstExportedActivityDirect(appCtx, targetPkg)
                    }
                }, 380L)
            }, 950L)
        }, 900L)
    }

    private fun launchFirstExportedActivityDirect(context: Context, packageName: String): Boolean {
        return runCatching {
            val pm = context.packageManager
            val pkgInfo = pm.getPackageInfo(packageName, PackageManager.GET_ACTIVITIES)
            val act = pkgInfo.activities?.firstOrNull { it.exported && it.enabled } ?: return false
            val intent = Intent(Intent.ACTION_MAIN).apply {
                setClassName(packageName, act.name)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    private fun startSafe(context: Context, intent: Intent): Boolean {
        return runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    fun foldVietnamese(input: String): String = foldVi(input)

    fun getAppLabel(context: Context, packageName: String): String {
        return runCatching {
            val pm = context.packageManager
            val appInfo = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(appInfo)?.toString()?.trim().takeIf { !it.isNullOrBlank() } ?: packageName
        }.getOrElse { packageName }
    }

    /**
     * Phân giải tên ứng dụng người dùng nói thành cặp (packageName, tên hiển thị) trên đầu OXPRO.
     * Dùng chung cho cả lệnh Mở app và lệnh Tắt / Đóng app.
     */
    fun resolveAppBySpokenName(context: Context, spokenNameRaw: String): Pair<String, String>? {
        val norm = foldVi(spokenNameRaw)
        if (norm.length < 2) return null

        val pm = context.packageManager
        fun isInstalled(pkg: String): Boolean = runCatching { pm.getApplicationInfo(pkg, 0); true }.getOrDefault(false)

        // 1. Các nhóm đặc thù ô tô (Camera 360, Hành trình, Radio, CarPlay)
        if (norm.contains("360") || norm.contains("cam 360") || norm.contains("camera 360")) {
            val saved = PrefsManager(context).cam360Package
            if (saved.isNotBlank() && isInstalled(saved)) return saved to "Camera 360"
            CAM360_PACKAGES.firstOrNull { isInstalled(it) }?.let { return it to "Camera 360" }
        }
        if (norm.contains("hanh trinh") || norm.contains("dvr") || norm.contains("dashcam")) {
            DASHCAM_PACKAGES.firstOrNull { isInstalled(it) }?.let { return it to "Camera hành trình" }
        }
        if (norm.contains("radio") || norm == "fm" || norm.contains("dai fm")) {
            RADIO_PACKAGES.firstOrNull { isInstalled(it) }?.let { return it to "Radio FM" }
        }
        if (norm.contains("carplay") || norm.contains("zlink") || norm.contains("carlink") || norm.contains("android auto")) {
            CARPLAY_PACKAGES.firstOrNull { isInstalled(it) }?.let { return it to "CarPlay / Android Auto" }
        }

        // 2. Bảng ánh xạ tên ứng dụng quen thuộc
        for ((aliases, pkgs) in APP_ALIAS_PACKAGES) {
            if (aliases.any { norm == it || norm.contains(it) }) {
                for (pkg in pkgs) {
                    if (isInstalled(pkg)) {
                        return pkg to getAppLabel(context, pkg)
                    }
                }
            }
        }

        // 3. Khớp mờ trên toàn bộ ứng dụng có icon
        val installed = listLauncherApps(context)
        val queryTokens = norm.split(' ').filter { it.length >= 2 }.toSet()
        var bestApp: InstalledApp? = null
        var bestScore = 0
        for (app in installed) {
            if (app.packageName == context.packageName) continue
            val lbl = app.labelNorm
            if (lbl.isBlank()) continue
            val score = when {
                lbl == norm -> 100
                lbl.startsWith(norm) -> 82
                lbl.contains(norm) -> 70
                norm.contains(lbl) && lbl.length >= 3 -> 64
                else -> {
                    val appTokens = lbl.split(' ').filter { it.length >= 2 }.toSet()
                    if (queryTokens.isNotEmpty() && appTokens.isNotEmpty()) {
                        val overlap = queryTokens.count { qt -> appTokens.any { at -> at == qt || at.startsWith(qt) } }
                        val ratio = overlap.toDouble() / queryTokens.size.toDouble()
                        if (overlap >= 1 && ratio >= 0.65) (overlap * 22 + (ratio * 20).toInt()) else 0
                    } else 0
                }
            }
            if (score > bestScore) {
                bestScore = score
                bestApp = app
            }
        }
        return if (bestApp != null && bestScore >= 40) bestApp.packageName to bestApp.label else null
    }

    private fun foldVi(input: String): String {
        val lower = input.lowercase(Locale.ROOT).replace('đ', 'd')
        val decomposed = Normalizer.normalize(lower, Normalizer.Form.NFD)
        val stripped = DIACRITICS_REGEX.replace(decomposed, "")
        return MULTI_SPACE_REGEX.replace(NON_ALNUM_REGEX.replace(stripped, " "), " ").trim()
    }
}
