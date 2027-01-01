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
        listOf("smarttube", "smart tube") to listOf(
            "com.liskovsoft.smarttubetv.beta",
            "com.liskovsoft.smarttubetv.stable",
            "com.teamsmart.videomanager.tv"
        ),
        listOf("revanced", "youtube revanced", "rvx", "vanced") to listOf(
            "app.revanced.android.youtube",
            "app.rvx.android.youtube",
            "com.vanced.android.youtube",
            "com.vanced.android.apps.youtube"
        ),
        listOf("youtube", "du tup") to listOf(
            "app.revanced.android.youtube",
            "app.rvx.android.youtube",
            "com.vanced.android.youtube",
            "com.google.android.youtube",
            "com.liskovsoft.smarttubetv.beta",
            "com.liskovsoft.smarttubetv.stable",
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

    private val YT_SMARTTUBE_PACKAGES = listOf(
        "com.liskovsoft.smarttubetv.beta",
        "com.liskovsoft.smarttubetv.stable",
        "com.teamsmart.videomanager.tv"
    )
    private val YT_REVANCED_PACKAGES = listOf(
        "app.revanced.android.youtube",
        "app.rvx.android.youtube",
        "com.vanced.android.youtube",
        "com.vanced.android.apps.youtube"
    )
    private val YT_OFFICIAL_PACKAGES = listOf(
        "com.google.android.youtube",
        "com.google.android.youtube.tv"
    )
    private val YT_NEWPIPE_PACKAGES = listOf(
        "org.schabi.newpipe",
        "free.tube.premium.advanced.tuber"
    )

    private val NAV_VIETMAP_LIVE_PACKAGES = listOf(
        "vn.vietmap.live"
    )
    private val NAV_GOOGLE_MAPS_PACKAGES = listOf(
        "com.google.android.apps.maps"
    )
    private val NAV_VIETMAP_S2_PACKAGES = listOf(
        "vn.vietmap.s2",
        "vn.vietmap.s1"
    )
    private val NAV_GOFA_PACKAGES = listOf(
        "vn.gofa.app",
        "com.gofa.app",
        "com.gofa.map"
    )
    private val NAV_NAVITEL_PACKAGES = listOf(
        "com.navitel"
    )

    private fun isPkgInstalled(context: Context, pkg: String): Boolean {
        return runCatching {
            context.packageManager.getPackageInfo(pkg, 0)
            true
        }.getOrDefault(false)
    }

    fun isYouTubeModeInstalled(context: Context, modeKey: String): Boolean {
        val list = when (modeKey.uppercase(Locale.ROOT)) {
            "SMARTTUBE" -> YT_SMARTTUBE_PACKAGES
            "REVANCED" -> YT_REVANCED_PACKAGES
            "YOUTUBE" -> YT_OFFICIAL_PACKAGES
            "NEWPIPE" -> YT_NEWPIPE_PACKAGES
            else -> YT_REVANCED_PACKAGES + YT_OFFICIAL_PACKAGES + YT_SMARTTUBE_PACKAGES + YT_NEWPIPE_PACKAGES
        }
        if (list.any { isPkgInstalled(context, it) }) return true
        val installed = listLauncherApps(context)
        return when (modeKey.uppercase(Locale.ROOT)) {
            "SMARTTUBE" -> installed.any { it.packageName.lowercase(Locale.ROOT).contains("smarttube") || it.labelNorm.contains("smarttube") }
            "REVANCED" -> installed.any { val p = it.packageName.lowercase(Locale.ROOT); p.contains("revanced") || p.contains("rvx") || it.labelNorm.contains("revanced") }
            "YOUTUBE" -> installed.any { it.packageName == "com.google.android.youtube" || it.packageName == "com.google.android.youtube.tv" }
            "NEWPIPE" -> installed.any { val p = it.packageName.lowercase(Locale.ROOT); p.contains("newpipe") || p.contains("tuber") }
            else -> false
        }
    }

    fun resolvePreferredYouTubePackage(context: Context): String? {
        val mode = PrefsManager(context).preferredYouTubeApp.uppercase(Locale.ROOT)
        val primaryList = when (mode) {
            "SMARTTUBE" -> YT_SMARTTUBE_PACKAGES
            "REVANCED" -> YT_REVANCED_PACKAGES
            "YOUTUBE" -> YT_OFFICIAL_PACKAGES
            "NEWPIPE" -> YT_NEWPIPE_PACKAGES
            else -> YT_REVANCED_PACKAGES + YT_OFFICIAL_PACKAGES + YT_SMARTTUBE_PACKAGES + YT_NEWPIPE_PACKAGES
        }
        primaryList.firstOrNull { isPkgInstalled(context, it) }?.let { return it }

        // Tìm theo tên/package nếu là bản mod/fork khác package ID
        val installed = listLauncherApps(context)
        val forkMatch = when (mode) {
            "SMARTTUBE" -> installed.firstOrNull { it.packageName.lowercase(Locale.ROOT).contains("smarttube") || it.labelNorm.contains("smarttube") }
            "REVANCED" -> installed.firstOrNull { val p = it.packageName.lowercase(Locale.ROOT); p.contains("revanced") || p.contains("rvx") || it.labelNorm.contains("revanced") }
            "NEWPIPE" -> installed.firstOrNull { val p = it.packageName.lowercase(Locale.ROOT); p.contains("newpipe") || p.contains("tuber") }
            else -> null
        }
        if (forkMatch != null) return forkMatch.packageName

        // Dự phòng: trả về bất kỳ app YouTube nào đang có trên máy
        val allFallback = YT_REVANCED_PACKAGES + YT_OFFICIAL_PACKAGES + YT_SMARTTUBE_PACKAGES + YT_NEWPIPE_PACKAGES
        allFallback.firstOrNull { isPkgInstalled(context, it) }?.let { return it }
        return installed.firstOrNull { app ->
            val pl = app.packageName.lowercase(Locale.ROOT)
            (pl.contains("youtube") && !pl.contains("music")) || pl.contains("revanced") || pl.contains("smarttube")
        }?.packageName
    }

    fun navDisplayNameForPackage(pkg: String): String = when (pkg) {
        "vn.vietmap.live" -> "Vietmap Live"
        "com.google.android.apps.maps" -> "Google Maps"
        "vn.vietmap.s2" -> "Vietmap S2"
        "vn.vietmap.s1" -> "Vietmap S1"
        "vn.gofa.app", "com.gofa.app", "com.gofa.map" -> "Gofa"
        "com.navitel" -> "Navitel"
        else -> when {
            pkg.contains("vietmap", ignoreCase = true) -> "Vietmap"
            pkg.contains("gofa", ignoreCase = true) -> "Gofa"
            pkg.contains("navitel", ignoreCase = true) -> "Navitel"
            pkg.contains("maps", ignoreCase = true) -> "Google Maps"
            else -> "Bản đồ"
        }
    }

    fun isNavModeInstalled(context: Context, modeKey: String): Boolean {
        val list = when (modeKey.uppercase(Locale.ROOT)) {
            "VIETMAP_LIVE" -> NAV_VIETMAP_LIVE_PACKAGES
            "GOOGLE_MAPS" -> NAV_GOOGLE_MAPS_PACKAGES
            "VIETMAP_S2" -> NAV_VIETMAP_S2_PACKAGES
            "GOFA" -> NAV_GOFA_PACKAGES
            "NAVITEL" -> NAV_NAVITEL_PACKAGES
            else -> NAV_VIETMAP_LIVE_PACKAGES + NAV_GOOGLE_MAPS_PACKAGES + NAV_VIETMAP_S2_PACKAGES + NAV_GOFA_PACKAGES + NAV_NAVITEL_PACKAGES
        }
        return list.any { isPkgInstalled(context, it) }
    }

    fun resolvePreferredNavPackage(context: Context, overrideMode: String? = null): Pair<String, String>? {
        val mode = (overrideMode ?: PrefsManager(context).preferredNavApp).trim().uppercase(Locale.ROOT)
        val primaryList = when (mode) {
            "VIETMAP_LIVE" -> NAV_VIETMAP_LIVE_PACKAGES
            "GOOGLE_MAPS" -> NAV_GOOGLE_MAPS_PACKAGES
            "VIETMAP_S2" -> NAV_VIETMAP_S2_PACKAGES
            "GOFA" -> NAV_GOFA_PACKAGES
            "NAVITEL" -> NAV_NAVITEL_PACKAGES
            else -> NAV_VIETMAP_LIVE_PACKAGES + NAV_GOOGLE_MAPS_PACKAGES + NAV_VIETMAP_S2_PACKAGES + NAV_GOFA_PACKAGES + NAV_NAVITEL_PACKAGES
        }
        primaryList.firstOrNull { isPkgInstalled(context, it) }?.let { pkg ->
            return pkg to navDisplayNameForPackage(pkg)
        }
        val fallbackList = NAV_VIETMAP_LIVE_PACKAGES + NAV_GOOGLE_MAPS_PACKAGES + NAV_VIETMAP_S2_PACKAGES + NAV_GOFA_PACKAGES + NAV_NAVITEL_PACKAGES
        fallbackList.firstOrNull { isPkgInstalled(context, it) }?.let { pkg ->
            return pkg to navDisplayNameForPackage(pkg)
        }
        return null
    }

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
                FrozenZingHiddenPlayer.stop()
                HiddenMusicPlayer.stop()
                return openRadio(context)
            }
            norm.contains("carplay") || norm.contains("zlink") || norm.contains("carlink") || norm.contains("android auto") -> {
                return openCarPlay(context)
            }
            (norm == "youtube" || norm == "du tup" || norm == "iu tup") -> {
                FrozenZingHiddenPlayer.stop()
                HiddenMusicPlayer.stop()
                val ytPkg = resolvePreferredYouTubePackage(context)
                if (ytPkg != null && launchPackage(context, ytPkg)) {
                    return LaunchOutcome(true, "YouTube")
                }
            }
        }

        // 2. Bảng ánh xạ tên ứng dụng quen thuộc
        for ((aliases, pkgs) in APP_ALIAS_PACKAGES) {
            if (aliases.any { norm == it || norm.contains(it) }) {
                for (pkg in pkgs) {
                    val pl = pkg.lowercase(Locale.ROOT)
                    if (pl.contains("youtube") || pl.contains("revanced") || pl.contains("smarttube") ||
                        pl.contains("vanced") || pl.contains("tiktok") || pl.contains("musically") ||
                        pl.contains("trill") || pl.contains("netflix") || pl.contains("vtvgo") ||
                        pl.contains("fptplay") || pl.contains("vieon") || pl.contains("spotify") ||
                        pl.contains("zing") || pl.contains("nct")
                    ) {
                        FrozenZingHiddenPlayer.stop()
                        HiddenMusicPlayer.stop()
                    }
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

    @Volatile
    private var cachedHomeClassName: String? = null

    private fun resolveHomeComponentCached(appCtx: Context): Pair<String, String?>? {
        val now = System.currentTimeMillis()
        val curPkg = cachedHomePkgName
        if (!curPkg.isNullOrBlank() && curPkg != "android" && now - cachedHomePkgAtMs < 300_000L) {
            return curPkg to cachedHomeClassName
        }
        val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val resolved = runCatching {
            appCtx.packageManager.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo
        }.getOrNull()
        if (resolved != null && resolved.packageName != "android" && resolved.packageName != appCtx.packageName) {
            cachedHomePkgName = resolved.packageName
            cachedHomeClassName = resolved.name
            cachedHomePkgAtMs = now
            return resolved.packageName to resolved.name
        }
        // Nếu resolveActivity trả về "android" (ResolverActivity) -> quét danh sách Launcher thật trên đầu OXPRO
        val allHomes = runCatching {
            appCtx.packageManager.queryIntentActivities(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
        }.getOrDefault(emptyList())
        val picked = allHomes
            .mapNotNull { it.activityInfo }
            .filter { it.packageName != "android" && it.packageName != appCtx.packageName }
            .sortedByDescending { info ->
                val p = info.packageName.lowercase(Locale.ROOT)
                when {
                    p.contains("fyt") || p.contains("syu") || p.contains("oxpro") -> 100
                    p.contains("launcher3") || p.contains("car.launcher") || p.contains("carlauncher") -> 80
                    p.contains("launcher") || p == "com.ts.mainui" -> 60
                    else -> 20
                }
            }
            .firstOrNull()
        if (picked != null) {
            cachedHomePkgName = picked.packageName
            cachedHomeClassName = picked.name
            cachedHomePkgAtMs = now
            return picked.packageName to picked.name
        }
        return null
    }

    private fun resolveHomePackageCached(appCtx: Context): String? {
        return resolveHomeComponentCached(appCtx)?.first
    }

    private fun launchHomeIntentExplicit(appCtx: Context, homeComp: Pair<String, String?>? = resolveHomeComponentCached(appCtx)): Boolean {
        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED or
            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
        val targetIntent = if (homeComp != null && !homeComp.second.isNullOrBlank()) {
            Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                component = android.content.ComponentName(homeComp.first, homeComp.second!!)
                addFlags(flags)
            }
        } else {
            Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addFlags(flags)
            }
        }
        // Gửi qua PendingIntent (kèm opt-in BAL cho Android 14+ và miễn chặn khi có SYSTEM_ALERT_WINDOW)
        val piSent = sendPendingActivityBalSafe(appCtx, 9001, targetIntent)
        if (startSafe(appCtx, targetIntent) || piSent) return true
        val homePkg = homeComp?.first
        if (!homePkg.isNullOrBlank() && homePkg != "android" && homePkg != appCtx.packageName) {
            val explicitLauncher = appCtx.packageManager.getLaunchIntentForPackage(homePkg)
            if (explicitLauncher != null) {
                explicitLauncher.addFlags(flags)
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
        OxproSystemController.cancelPendingCloseApp()
        val seq = goHomeSeq.incrementAndGet()
        val appCtx = context.applicationContext
        val acc = OxproAccessibilityService.instance

        val beforePkg = acc?.getLiveActiveWindowPackage().orEmpty()
        val beforeLow = beforePkg.lowercase(Locale.ROOT)
        val cam360Active = (System.currentTimeMillis() - lastCamera360OpenMs < 90_000L) ||
            (acc?.hasAnyCamera360Window() == true) ||
            beforeLow.contains("avm") || beforeLow.contains("cam360") || beforeLow.contains("camera360") ||
            beforeLow.contains("car360") || beforeLow.contains("backcar") ||
            (beforeLow.contains("360") && !beforeLow.contains("launcher") && !beforeLow.contains("oxpro"))

        val homeComp = resolveHomeComponentCached(appCtx)
        val homePkg = homeComp?.first
        val homeCls = homeComp?.second

        // Nếu thực sự đang mở toàn màn hình Camera 360 -> đóng lớp 360 trước rồi vẫn chạy tiếp chuỗi xác minh về Home
        if (cam360Active) {
            FytSyuCanbusBridge.exitCamera360Ipc()
            for (action in listOf(
                "com.syu.avm.close", "com.syu.avm.exit", "com.syu.camera360.close",
                "com.syu.camera360.exit", "com.fyt.avm.close", "com.ts.MainUI.BACK"
            )) {
                runCatching { appCtx.sendBroadcast(Intent(action)) }
            }
            acc?.clickCamera360ExitButton()
            acc?.performBackAction()
            lastCamera360OpenMs = 0L
        }

        // Tầng 1 (0ms — VÔ ĐIỀU KIỆN): Luôn chạm thẳng nút Home thật/ảo ngay lập tức (ưu tiên tọa độ đã chấm trên OXPRO),
        // đồng thời bắn song song GLOBAL_ACTION_HOME + gọi thẳng Launcher OXPRO + MCU Home IPC
        if (acc != null) {
            val tappedSaved = acc.tapSavedCustomHomeButton()
            if (!tappedSaved) {
                acc.clickSystemHomeButton(allowCornerFallback = true)
            }
            acc.performHomeAction()
            acc.launchHomeFromAccessibility(homePkg, homeCls, preferExplicitComponent = true)
        } else {
            launchHomeIntentExplicit(appCtx, homeComp)
        }
        FytSyuCanbusBridge.pressHomeKeyIpc()

        // Tầng 2 (220ms): Nếu vẫn chưa về Launcher (VD: YouTube ngang / app toàn màn hình ẩn thanh trạng thái)
        // -> tự vuốt nhẹ mép trên để hiện thanh OXPRO rồi chạm lại tọa độ Home + phát Broadcast FYT
        mainHandler.postDelayed({
            if (goHomeSeq.get() != seq) return@postDelayed
            val curAcc = OxproAccessibilityService.instance
            val live1 = curAcc?.getLiveActiveWindowPackage().orEmpty()
            val stuckInSameApp = beforePkg.isNotBlank() && !isHomeOrLauncherPkg(appCtx, beforePkg) && live1 == beforePkg
            if (live1.isBlank() || !isHomeOrLauncherPkg(appCtx, live1) || stuckInSameApp) {
                curAcc?.revealStatusBarAndPressHome()
                launchHomeIntentExplicit(appCtx, homeComp)
                FytSyuCanbusBridge.pressHomeKeyIpc()
                for (action in listOf(
                    "com.syu.ms.home", "com.syu.ms.action.HOME", "com.fyt.home",
                    "com.ts.MainUI.HOME", "com.xyauto.home"
                )) {
                    runCatching { appCtx.sendBroadcast(Intent(action)) }
                }
            }
        }, 220L)

        // Tầng 3 (620ms): Dự phòng cuối nếu vẫn kẹt -> Back + chạm thẳng tọa độ Home / nút Home ảo + gọi thẳng Launcher OXPRO
        mainHandler.postDelayed({
            if (goHomeSeq.get() != seq) return@postDelayed
            val curAcc = OxproAccessibilityService.instance
            val live2 = curAcc?.getLiveActiveWindowPackage().orEmpty()
            if (live2.isBlank() || !isHomeOrLauncherPkg(appCtx, live2)) {
                curAcc?.performBackAction()
                if (curAcc != null && !curAcc.tapSavedCustomHomeButton()) {
                    curAcc.clickSystemHomeButton(allowCornerFallback = true)
                }
                curAcc?.launchHomeFromAccessibility(homePkg, homeCls, preferExplicitComponent = true)
                launchHomeIntentExplicit(appCtx, homeComp)
            }
        }, 620L)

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
        val rawSys = runCatching {
            Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, -1)
        }.getOrDefault(-1)
        val curPct = OxproAccessibilityService.lastAppliedBrightnessPct
            ?: FytSyuCanbusBridge.liveMcuBrightness?.coerceIn(5, 100)
            ?: if (rawSys >= 0) kotlin.math.round((rawSys * 100f) / 255f).toInt().coerceIn(5, 100) else 55
        val nextPct = (if (increase) curPct + 20 else curPct - 20).coerceIn(10, 100)
        return OxproSystemController.setScreenBrightnessPercent(context, nextPct).spokenReply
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

    /**
     * Mở trực tiếp thẻ thông tin, đánh giá sao, ảnh và giờ mở cửa của địa điểm/quán ăn trên Google Maps
     * (khác với google.navigation vốn nhảy thẳng vào chỉ đường).
     */
    fun openGoogleMapsPlaceInfo(
        context: Context,
        query: String,
        lat: Double? = null,
        lon: Double? = null
    ): Boolean {
        val qTrim = query.trim().ifBlank { "quán ăn ngon gần đây" }
        val encodedQ = Uri.encode(qTrim)
        val fallbackAnchor = if (lat == null || lon == null) OnlineQuickLookupEngine.getBestAvailableCoords(context) else null
        val geoUri = when {
            lat != null && lon != null ->
                Uri.parse("geo:${String.format(Locale.US, "%.6f,%.6f", lat, lon)}?z=16&q=$encodedQ")
            fallbackAnchor != null ->
                Uri.parse("geo:${String.format(Locale.US, "%.6f,%.6f", fallbackAnchor.first, fallbackAnchor.second)}?z=15&q=$encodedQ")
            else ->
                Uri.parse("geo:0,0?z=15&q=$encodedQ")
        }
        val mapsPkg = "com.google.android.apps.maps"
        val intent = Intent(Intent.ACTION_VIEW, geoUri).apply {
            setPackage(mapsPkg)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        }
        if (runCatching { context.startActivity(intent); true }.getOrDefault(false)) {
            return true
        }
        val webUri = if (lat != null && lon != null) {
            Uri.parse("https://www.google.com/maps/search/?api=1&query=${String.format(Locale.US, "%.6f,%.6f", lat, lon)}")
        } else {
            Uri.parse("https://www.google.com/maps/search/?api=1&query=$encodedQ")
        }
        val fallback = Intent(Intent.ACTION_VIEW, webUri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(fallback); true }.getOrDefault(false)
    }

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
            startSafe(context, intent)
        }.getOrDefault(false)
    }

    private fun launchPackage(context: Context, pkg: String): Boolean {
        cancelPendingOpenVerify()
        val intent = runCatching {
            context.packageManager.getLaunchIntentForPackage(pkg)
        }.getOrNull() ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        val launched = startSafe(context, intent)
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
            val fg1 = OxproAccessibilityService.instance?.getLiveActiveWindowPackage().orEmpty()
            if (fg1 == targetPkg) return@postDelayed

            // Thích ứng bước 1: mở đích danh ComponentName launcher với REORDER_TO_FRONT + CLEAR_TOP (qua startSafe miễn chặn BAL)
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
                startSafe(appCtx, explicit)
            }.getOrDefault(false)

            if (!retriedExplicit) {
                launchFirstExportedActivityDirect(appCtx, targetPkg)
            }

            // Thích ứng bước 2: kiểm tra lại lần cuối sau 950ms; nếu vẫn bị kẹt màn hình -> về Home rồi mở lại qua startSafe
            mainHandler.postDelayed({
                if (openVerifySeq.get() != token) return@postDelayed
                val fg2 = OxproAccessibilityService.instance?.getLiveActiveWindowPackage().orEmpty()
                if (fg2 == targetPkg) return@postDelayed
                OxproAccessibilityService.instance?.performHomeAction()
                mainHandler.postDelayed({
                    if (openVerifySeq.get() != token) return@postDelayed
                    val retryIntent = appCtx.packageManager.getLaunchIntentForPackage(targetPkg)
                    if (retryIntent != null) {
                        retryIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                        startSafe(appCtx, retryIntent)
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
            startSafe(context, intent)
        }.getOrDefault(false)
    }

    private fun exitCamera360OverlayIfActive(appCtx: Context, targetIntent: Intent) {
        val targetPkg = (targetIntent.`package` ?: targetIntent.component?.packageName).orEmpty().lowercase(Locale.ROOT)
        if (targetPkg.contains("avm") || targetPkg.contains("cam360") || targetPkg.contains("camera360") || targetPkg.contains("car360") || targetPkg.contains("backcar")) {
            return
        }
        val acc = OxproAccessibilityService.instance
        val fgLow = acc?.getLiveActiveWindowPackage().orEmpty().lowercase(Locale.ROOT)
        val cam360Active = (System.currentTimeMillis() - lastCamera360OpenMs < 90_000L) ||
            (acc?.hasAnyCamera360Window() == true) ||
            fgLow.contains("avm") || fgLow.contains("cam360") || fgLow.contains("camera360") ||
            fgLow.contains("car360") || fgLow.contains("backcar") ||
            (fgLow.contains("360") && !fgLow.contains("launcher") && !fgLow.contains("oxpro"))
        if (!cam360Active) return
        FytSyuCanbusBridge.exitCamera360Ipc()
        for (action in listOf(
            "com.syu.avm.close", "com.syu.avm.exit", "com.syu.camera360.close",
            "com.syu.camera360.exit", "com.fyt.avm.close", "com.ts.MainUI.BACK"
        )) {
            runCatching { appCtx.sendBroadcast(Intent(action)) }
        }
        acc?.clickCamera360ExitButton()
        lastCamera360OpenMs = 0L
    }

    fun startSafe(context: Context, intent: Intent): Boolean {
        OxproSystemController.cancelPendingCloseApp()
        val appCtx = context.applicationContext
        // Kiểm tra trước xem Intent có Activity thật sự khớp không (tránh PendingIntent nuốt lỗi trả true giả)
        val prepared = Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val resolved = runCatching { prepared.resolveActivity(appCtx.packageManager) }.getOrNull()
        if (resolved == null) {
            return false
        }
        exitCamera360OverlayIfActive(appCtx, prepared)
        // 0. Nếu đang gọi từ một Activity hiện hữu trên màn hình (như Lab Test) -> mở trực tiếp ngay, miễn hoàn toàn chặn BAL
        if (context is android.app.Activity && !context.isFinishing && !context.isDestroyed) {
            val directOk = runCatching {
                context.startActivity(prepared)
                true
            }.getOrDefault(false)
            if (directOk) return true
        }
        // 1. Ưu tiên khởi chạy từ AccessibilityService (được Android 10–14 miễn chặn BAL & vượt khóa STOP_APP_SWITCHES)
        val acc = OxproAccessibilityService.instance
        if (acc != null && acc.startActivityFromAccessibility(prepared)) {
            return true
        }
        // 2. Dự phòng qua PendingIntent (kèm BAL opt-in Android 14+ & miễn chặn khi có cửa sổ nổi SYSTEM_ALERT_WINDOW)
        val reqCode = ((System.currentTimeMillis() and 0x7FFF).toInt()) + 2000
        val piSent = sendPendingActivityBalSafe(appCtx, reqCode, prepared)
        if (piSent) return true
        // 3. Fallback trực tiếp
        return runCatching {
            context.startActivity(prepared)
            true
        }.getOrDefault(false)
    }

    private fun sendPendingActivityBalSafe(appCtx: Context, reqCode: Int, intent: Intent): Boolean {
        return runCatching {
            val piFlags = android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
            val pi = android.app.PendingIntent.getActivity(appCtx, reqCode, intent, piFlags)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val opts = android.app.ActivityOptions.makeBasic()
                    .setPendingIntentBackgroundActivityStartMode(
                        android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                    )
                    .toBundle()
                pi.send(appCtx, 0, null, null, null, null, opts)
            } else {
                pi.send()
            }
            true
        }.getOrDefault(false)
    }

    fun foldVietnamese(input: String): String = foldVi(input)

    private val appLabelCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun getAppLabel(context: Context, packageName: String): String {
        if (packageName.isBlank()) return ""
        appLabelCache[packageName]?.let { return it }
        val resolved = runCatching {
            val pm = context.packageManager
            val appInfo = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(appInfo)?.toString()?.trim().takeIf { !it.isNullOrBlank() } ?: packageName
        }.getOrElse { packageName }
        if (appLabelCache.size > 180) appLabelCache.clear()
        appLabelCache[packageName] = resolved
        return resolved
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
