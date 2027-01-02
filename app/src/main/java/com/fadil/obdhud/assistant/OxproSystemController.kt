package com.fadil.obdhud.assistant

import android.Manifest
import android.app.ActivityManager
import android.app.AppOpsManager
import android.app.NotificationManager
import android.app.admin.DevicePolicyManager
import android.app.usage.UsageStatsManager
import android.content.pm.PackageManager
import android.os.PowerManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.fadil.obdhud.receiver.OxproDeviceAdminReceiver
import com.fadil.obdhud.obd.FytSyuCanbusBridge
import com.fadil.obdhud.service.OxproNotificationListenerService
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.view.KeyEvent
import com.fadil.obdhud.data.TelemetryData
import com.fadil.obdhud.service.OxproAccessibilityService
import java.util.Locale

/**
 * Bộ tổng chỉ huy đầu Android ô tô OXPRO X360 (FYT/UIS7862):
 * - Biết chính xác ứng dụng đang mở trên màn hình & các ứng dụng gần đây (Trợ năng + UsageStats).
 * - Tắt hẳn bất kỳ ứng dụng nào người dùng muốn (Media Stop + killBackgroundProcesses + FYT broadcast + Auto Force-Stop qua Trợ năng).
 * - Đọc toàn bộ tình trạng đầu OXPRO (App đang mở, RAM trống, CPU, âm lượng, độ sáng, Wi-Fi, Bluetooth, GPS) để báo cáo và cấp ngữ cảnh cho AI.
 * - Can thiệp hệ thống bằng giọng nói: chia đôi màn hình, quay lại, đa nhiệm, thông báo, chụp màn hình, tắt màn hình, chỉnh độ sáng/âm lượng chính xác, dọn RAM, bấm nút trên màn hình.
 */
object OxproSystemController {

    data class ActionOutcome(
        val success: Boolean,
        val spokenReply: String,
        val shouldAutoMinimize: Boolean = false
    )

    private val MEDIA_PACKAGES = setOf(
        "com.zing.mp3",
        "com.spotify.music",
        "com.google.android.apps.youtube.music",
        "ht.nct",
        "com.google.android.youtube",
        "app.revanced.android.youtube",
        "com.vanced.android.youtube",
        "com.liskovsoft.smarttubetv.beta",
        "com.teamsmart.videomanager.tv",
        "com.syu.radio",
        "com.fyt.radio",
        "com.android.fmradio",
        "com.ss.android.ugc.trill",
        "com.zhiliaoapp.musically"
    )

    private val PROTECTED_PACKAGES = setOf(
        "com.android.systemui",
        "com.android.settings",
        "android"
    )

    fun isAccessibilityEnabled(context: Context): Boolean {
        if (OxproAccessibilityService.isConnected && OxproAccessibilityService.instance != null) return true
        return runCatching {
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
            enabled.contains(context.packageName, ignoreCase = true)
        }.getOrDefault(false)
    }

    /**
     * Tự động bật lại / ép Android kết nối lại Dịch vụ Trợ năng sau khi đầu OXPRO ngủ sâu ACC hoặc cập nhật APK:
     * - Lớp 1: Ghi thẳng Settings.Secure (nếu đã cấp WRITE_SECURE_SETTINGS qua ADB/ROM hệ thống).
     * - Lớp 2: Nếu dịch vụ bị "treo xác sống" (có tên trong danh sách nhưng mất kết nối) -> tắt/bật lại để ép rebind.
     */
    fun tryAutoRestoreAccessibility(context: Context): Boolean {
        if (OxproAccessibilityService.isConnected && OxproAccessibilityService.instance != null) return true
        val serviceId = "${context.packageName}/${OxproAccessibilityService::class.java.name}"
        val shortServiceId = "${context.packageName}/.service.OxproAccessibilityService"
        return runCatching {
            val cr = context.contentResolver
            val current = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            val parts = current.split(':').map { it.trim() }.filter { it.isNotBlank() }
            val alreadyListed = parts.any { it.equals(serviceId, ignoreCase = true) || it.equals(shortServiceId, ignoreCase = true) }
            val withoutSelf = parts.filterNot { it.equals(serviceId, ignoreCase = true) || it.equals(shortServiceId, ignoreCase = true) }
            val withSelf = (withoutSelf + serviceId).joinToString(":")

            // Nếu đã có trong danh sách nhưng bị mất kết nối (zombie) -> gỡ tạm rồi gắn lại để Android rebind ngay
            if (alreadyListed) {
                Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, withoutSelf.joinToString(":"))
                runCatching { Thread.sleep(150L) }
            }
            val okPut = Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, withSelf)
            val okEnable = Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            okPut && okEnable
        }.getOrDefault(false)
    }

    fun hasUsageStatsPermission(context: Context): Boolean {
        return runCatching {
            val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
            }
            mode == AppOpsManager.MODE_ALLOWED
        }.getOrDefault(false)
    }

    fun hasWriteSettingsPermission(context: Context): Boolean {
        return runCatching { Settings.System.canWrite(context) }.getOrDefault(false)
    }

    private fun openSettingsSafe(context: Context, primaryIntent: Intent, fallbackToast: String) {
        val opened = runCatching {
            val prepared = Intent(primaryIntent).apply {
                if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (prepared.resolveActivity(context.packageManager) == null) return@runCatching false
            context.startActivity(prepared)
            true
        }.getOrDefault(false)
        if (opened) return

        val openedGeneral = runCatching {
            val fallback = Intent(Settings.ACTION_SETTINGS).apply {
                if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(fallback)
            true
        }.getOrDefault(false)
        android.widget.Toast.makeText(
            context,
            if (openedGeneral) fallbackToast else "Bản ROM đầu OXPRO này không mở trực tiếp được mục cài đặt này ạ.",
            android.widget.Toast.LENGTH_LONG
        ).show()
    }

    fun openAccessibilitySettings(context: Context) {
        openSettingsSafe(
            context,
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
            "Anh mở Cài đặt → Hỗ trợ tiếp cận (Trợ năng) để bật Fadil HUD nhé!"
        )
    }

    fun openUsageStatsSettings(context: Context) {
        openSettingsSafe(
            context,
            Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS),
            "Anh mở Cài đặt → Quyền truy cập dữ liệu sử dụng để bật Fadil HUD nhé!"
        )
    }

    fun openWriteSettingsPermission(context: Context) {
        val direct = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${context.packageName}"))
        val ok = runCatching {
            if (context !is android.app.Activity) direct.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (direct.resolveActivity(context.packageManager) == null) return@runCatching false
            context.startActivity(direct)
            true
        }.getOrDefault(false)
        if (!ok) {
            openSettingsSafe(
                context,
                Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS),
                "Anh mở Cài đặt → Sửa đổi cài đặt hệ thống để cấp quyền chỉnh độ sáng cho Fadil HUD nhé!"
            )
        }
    }

    fun isNotificationListenerEnabled(context: Context): Boolean {
        if (OxproNotificationListenerService.isConnected) return true
        return runCatching {
            val flat = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners").orEmpty()
            flat.contains(context.packageName, ignoreCase = true)
        }.getOrDefault(false)
    }

    fun openNotificationListenerSettings(context: Context) {
        openSettingsSafe(
            context,
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS),
            "Anh mở Cài đặt → Quyền truy cập thông báo để bật Fadil HUD nhé!"
        )
    }

    fun isDeviceAdminEnabled(context: Context): Boolean {
        return runCatching {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return false
            dpm.isAdminActive(OxproDeviceAdminReceiver.componentName(context))
        }.getOrDefault(false)
    }

    fun requestDeviceAdmin(context: Context) {
        if (isDeviceAdminEnabled(context)) {
            android.widget.Toast.makeText(
                context,
                "Quyền Quản trị tắt màn hình đã bật sẵn rồi ạ!",
                android.widget.Toast.LENGTH_SHORT
            ).show()
            return
        }
        val addIntent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
            putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, OxproDeviceAdminReceiver.componentName(context))
            putExtra(
                DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                "Cho phép Fadil HUD tắt màn hình OXPRO tức thì bằng giọng nói khi đi ban đêm."
            )
        }
        // Quan trọng: KHÔNG gắn FLAG_ACTIVITY_NEW_TASK khi gọi từ Activity vì DeviceAdminAdd của Android sẽ tự đóng im lặng nếu mất callingPackage!
        val openedDirect = runCatching {
            if (addIntent.resolveActivity(context.packageManager) == null) return@runCatching false
            if (context is android.app.Activity) {
                context.startActivityForResult(addIntent, 9102)
            } else {
                addIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(addIntent)
            }
            true
        }.getOrDefault(false)
        if (openedDirect) return

        // Dự phòng 1: Mở thẳng danh sách Ứng dụng quản trị thiết bị trong Cài đặt Android
        val openedAdminList = runCatching {
            val listIntent = Intent().apply {
                component = android.content.ComponentName(
                    "com.android.settings",
                    "com.android.settings.Settings\$DeviceAdminSettingsActivity"
                )
                if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (listIntent.resolveActivity(context.packageManager) == null) return@runCatching false
            context.startActivity(listIntent)
            android.widget.Toast.makeText(
                context,
                "Anh chọn bật 'Fadil HUD — Tắt màn hình tức thì' trong danh sách nhé!",
                android.widget.Toast.LENGTH_LONG
            ).show()
            true
        }.getOrDefault(false)
        if (openedAdminList) return

        // Dự phòng 2: Mở mục Bảo mật (trên một số bản ROM OXPRO đã cắt trang Quản trị thiết bị -> dùng Trợ năng tắt màn vẫn được)
        val openedSec = runCatching {
            val secIntent = Intent(Settings.ACTION_SECURITY_SETTINGS).apply {
                if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(secIntent)
            android.widget.Toast.makeText(
                context,
                "ROM OXPRO ẩn hộp thoại Quản trị thiết bị — anh tìm mục Quản trị thiết bị trong Bảo mật, hoặc bật Trợ năng OXPRO để tắt màn hình ngay!",
                android.widget.Toast.LENGTH_LONG
            ).show()
            true
        }.getOrDefault(false)
        if (!openedSec) {
            android.widget.Toast.makeText(
                context,
                "Bản ROM đầu OXPRO này không hỗ trợ Quản trị thiết bị; anh chỉ cần bật Trợ năng OXPRO là vẫn tắt màn hình được ạ!",
                android.widget.Toast.LENGTH_LONG
            ).show()
        }
    }

    fun hasNotificationPolicyAccess(context: Context): Boolean {
        return runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
            nm.isNotificationPolicyAccessGranted
        }.getOrDefault(false)
    }

    fun openNotificationPolicySettings(context: Context) {
        openSettingsSafe(
            context,
            Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS),
            "Anh mở Cài đặt → Không làm phiền để cấp quyền cho Fadil HUD nhé!"
        )
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        return runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
            pm.isIgnoringBatteryOptimizations(context.packageName)
        }.getOrDefault(false)
    }

    fun hasReadPhoneStatePermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Lấy cặp (packageName, tên hiển thị) của ứng dụng đang mở trên màn hình OXPRO.
     * Ưu tiên OxproAccessibilityService (<50ms), fallback sang UsageStatsManager.
     */
    fun getCurrentForegroundApp(context: Context): Pair<String, String>? {
        val accPkg = OxproAccessibilityService.currentForegroundPackage
        if (accPkg.isNotBlank() && accPkg != context.packageName) {
            val lbl = OxproAccessibilityService.currentForegroundLabel.ifBlank {
                CarAppLauncher.getAppLabel(context, accPkg)
            }
            return accPkg to lbl
        }

        if (hasUsageStatsPermission(context)) {
            return runCatching {
                val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return null
                val end = System.currentTimeMillis()
                val stats = usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, end - 120_000L, end)
                    .orEmpty()
                    .filter { it.packageName != context.packageName && !PROTECTED_PACKAGES.contains(it.packageName) }
                val latest = stats.maxByOrNull { it.lastTimeUsed } ?: return null
                latest.packageName to CarAppLauncher.getAppLabel(context, latest.packageName)
            }.getOrNull()
        }
        return null
    }

    fun getRecentAppsLabels(context: Context, limit: Int = 5): List<String> {
        val accRecent = OxproAccessibilityService.getRecentAppsSnapshot(limit)
            .map { it.second }
            .filter { it.isNotBlank() }
        if (accRecent.isNotEmpty()) return accRecent

        if (hasUsageStatsPermission(context)) {
            return runCatching {
                val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return emptyList()
                val end = System.currentTimeMillis()
                usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, end - 30 * 60_000L, end)
                    .orEmpty()
                    .filter { it.packageName != context.packageName && !PROTECTED_PACKAGES.contains(it.packageName) }
                    .sortedByDescending { it.lastTimeUsed }
                    .take(limit)
                    .map { CarAppLauncher.getAppLabel(context, it.packageName) }
                    .distinct()
            }.getOrDefault(emptyList())
        }
        return emptyList()
    }

    @Volatile
    private var cachedHomePkg: String? = null
    @Volatile
    private var cachedHomePkgTimeMs: Long = 0L

    private fun resolveHomePackage(context: Context): String? {
        val now = System.currentTimeMillis()
        val cached = cachedHomePkg
        if (cached != null && now - cachedHomePkgTimeMs < 300_000L) return cached
        val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val resolved = runCatching {
            context.packageManager.resolveActivity(homeIntent, 0)?.activityInfo?.packageName
        }.getOrNull()
        cachedHomePkg = resolved
        cachedHomePkgTimeMs = now
        return resolved
    }

    private fun isLauncherPackage(context: Context, pkg: String): Boolean {
        val homePkg = resolveHomePackage(context)
        return pkg == homePkg || pkg.lowercase(Locale.ROOT).contains("launcher")
    }

    /**
     * Tắt ứng dụng theo tên người dùng nói ("Tắt YouTube", "Đóng Zing MP3", "Tắt Vietmap", "Đóng Zalo"...).
     */
    fun closeAppBySpokenName(context: Context, spokenNameRaw: String): ActionOutcome {
        val resolved = CarAppLauncher.resolveAppBySpokenName(context, spokenNameRaw)
            ?: return ActionOutcome(false, "Em không tìm thấy ứng dụng \"$spokenNameRaw\" trên màn hình OXPRO ạ.")
        val (pkg, label) = resolved
        return closePackageInternal(context, pkg, label)
    }

    /**
     * Tắt ứng dụng đang mở ngay trước mắt ("Tắt app này", "Đóng ứng dụng đang mở", "Thoát app này").
     */
    fun closeCurrentForegroundApp(context: Context): ActionOutcome {
        val fg = getCurrentForegroundApp(context)
        if (fg == null) {
            CarAppLauncher.goHome(context)
            return ActionOutcome(
                true,
                "Em đã đưa màn hình về trang chủ rồi ạ. Để em biết chính xác app đang mở và đóng hẳn từng app, anh bật giúp em Trợ năng Fadil-HUD trong Cài đặt nhé!"
            )
        }
        val (pkg, label) = fg
        if (isLauncherPackage(context, pkg)) {
            val floatingWidget = OxproAccessibilityService.instance?.findActiveFloatingWidgetPackage(PROTECTED_PACKAGES)
            if (floatingWidget != null) {
                return closePackageInternal(context, floatingWidget.first, floatingWidget.second)
            }
            return ActionOutcome(true, "Hiện màn hình đang ở trang chủ rồi, không có ứng dụng nào đang mở ạ.")
        }
        return closePackageInternal(context, pkg, label)
    }

    private fun closePackageInternal(context: Context, pkg: String, label: String): ActionOutcome {
        if (pkg == context.packageName || PROTECTED_PACKAGES.contains(pkg)) {
            return ActionOutcome(true, "Ứng dụng hệ thống này không nên tắt để tránh lỗi đầu xe ạ.")
        }

        // 1. Dừng trực tiếp MediaSession của đúng app này (nếu đã cấp quyền Đọc thông báo) + gửi MediaKey dự phòng
        OxproNotificationListenerService.stopMediaForPackage(context, pkg)
        val amAudio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (MEDIA_PACKAGES.contains(pkg) || amAudio?.isMusicActive == true) {
            runCatching {
                amAudio?.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE))
                amAudio?.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE))
                amAudio?.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_STOP))
                amAudio?.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_STOP))
            }
        }

        // Hủy mọi tác vụ tự mở lại app đang chờ (tránh xung đột khi người dùng vừa mở đã ra lệnh đóng)
        CarAppLauncher.cancelPendingOpenVerify()

        // 2. Thử kill background processes chuẩn Android + broadcast đóng app riêng của đầu FYT/SYU
        runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            am?.killBackgroundProcesses(pkg)
        }
        for (action in listOf(
            "com.syu.ms.kill_app", "com.fyt.kill_app", "com.xyauto.kill_app",
            "com.syu.ms.pip.close", "com.fyt.pip.close", "com.android.launcher.action.CLOSE_PIP"
        )) {
            runCatching {
                context.sendBroadcast(Intent(action).putExtra("package", pkg).putExtra("pkg", pkg))
            }
        }

        // 2B. Đóng ngay widget nổi / PiP của ứng dụng này nếu đang hiển thị trên màn hình
        OxproAccessibilityService.instance?.dismissAppWidgetOnHomeScreen(pkg, label)

        // 3. Thực thi ĐÓNG HẲN ngay lập tức qua Force-Stop Trợ năng TRƯỚC khi bấm Home
        //    (tránh kích hoạt khóa STOP_APP_SWITCHES 5 giây của Android 10+ sau khi bấm Home làm kẹt mở Cài đặt!)
        val closeToken = closeAppSeq.incrementAndGet()
        val appCtx = context.applicationContext
        val acc = OxproAccessibilityService.instance
        if (acc != null) {
            val triggered = acc.requestForceStopPackage(pkg, returnHomeAfter = true)
            if (triggered) {
                mainHandler.postDelayed({
                    if (closeAppSeq.get() != closeToken) return@postDelayed
                    val curAcc = OxproAccessibilityService.instance
                    val fgFinal = curAcc?.getLiveActiveWindowPackage().orEmpty()
                    if (fgFinal == pkg && curAcc != null) {
                        // Nếu Force-Stop qua Cài đặt bị ROM OEM chặn -> tự chuyển sang mở Đa nhiệm vuốt bay thẻ app rồi về Home!
                        curAcc.swipeAwayCurrentAppInRecentsAndGoHome()
                        mainHandler.postDelayed({
                            if (closeAppSeq.get() == closeToken) CarAppLauncher.goHome(appCtx)
                        }, 1_300L)
                    } else if (fgFinal == "com.android.settings" || fgFinal == pkg) {
                        CarAppLauncher.goHome(appCtx)
                    }
                    // Quét lại màn hình chính để đảm bảo widget / PiP của app cũng đã đóng sạch
                    curAcc?.dismissAppWidgetOnHomeScreen(pkg, label)
                    runCatching {
                        (appCtx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.killBackgroundProcesses(pkg)
                    }
                }, 2_600L)
                return ActionOutcome(true, "Dạ em đang đóng hẳn $label và widget trên màn hình chính ngay ạ!", shouldAutoMinimize = true)
            }
        }

        // Dự phòng khi chưa bật Trợ năng: về Home bằng nút Home + kill background
        CarAppLauncher.goHome(appCtx)
        return ActionOutcome(
            true,
            "Em đã đưa $label ra nền và dừng tiến trình phụ. Để tắt hẳn 100% ứng dụng trên đầu OXPRO, anh bật Trợ năng Fadil-HUD trong Cài đặt giúp em nhé!",
            shouldAutoMinimize = true
        )
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val closeAppSeq = java.util.concurrent.atomic.AtomicLong(0L)

    /**
     * Hủy các bộ đếm hậu kỳ của lệnh đóng app cũ ngay khi người dùng ra lệnh mở app / phát nhạc / về Home mới.
     */
    fun cancelPendingCloseApp() {
        closeAppSeq.incrementAndGet()
        OxproAccessibilityService.instance?.cancelPendingForceStop()
    }

    /**
     * Chia đôi màn hình mở song song 2 ứng dụng bằng 1 câu nói ("Chia đôi Vietmap và YouTube").
     */
    fun openSplitScreenTwoApps(context: Context, firstAppSpoken: String, secondAppSpoken: String): ActionOutcome {
        val acc = OxproAccessibilityService.instance
            ?: return ActionOutcome(
                false,
                "Để chia đôi màn hình mở 2 app cùng lúc, anh bật Trợ năng Fadil-HUD trong Cài đặt giúp em nhé!"
            )
        val app1 = CarAppLauncher.resolveAppBySpokenName(context, firstAppSpoken)
            ?: return ActionOutcome(false, "Em chưa tìm thấy ứng dụng \"$firstAppSpoken\" để chia đôi màn hình ạ.")
        val app2 = CarAppLauncher.resolveAppBySpokenName(context, secondAppSpoken)
            ?: return ActionOutcome(false, "Em chưa tìm thấy ứng dụng \"$secondAppSpoken\" để mở cùng ạ.")

        val launch1 = context.packageManager.getLaunchIntentForPackage(app1.first)
        val launch2 = context.packageManager.getLaunchIntentForPackage(app2.first)
        if (launch1 == null || launch2 == null) {
            return ActionOutcome(false, "Một trong hai ứng dụng không hỗ trợ mở giao diện chia đôi màn hình ạ.")
        }

        runCatching {
            launch1.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(launch1)
        }
        mainHandler.postDelayed({
            acc.performSplitScreenAction()
        }, 650L)
        mainHandler.postDelayed({
            runCatching {
                launch2.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT)
                context.startActivity(launch2)
            }
        }, 1_350L)

        return ActionOutcome(true, "Dạ em chia đôi màn hình mở ${app1.second} và ${app2.second} ngay ạ!", shouldAutoMinimize = true)
    }

    /**
     * Chuyển nhanh về ứng dụng vừa mở trước đó ("Quay lại app trước", "Đổi app").
     */
    fun switchToPreviousApp(context: Context): ActionOutcome {
        val curPkg = getCurrentForegroundApp(context)?.first.orEmpty()
        val recent = OxproAccessibilityService.getRecentAppsSnapshot(6)
        val target = recent.firstOrNull { (pkg, _) ->
            pkg.isNotBlank() && pkg != curPkg && pkg != context.packageName && !isLauncherPackage(context, pkg)
        }
        if (target != null) {
            val intent = context.packageManager.getLaunchIntentForPackage(target.first)
            if (intent != null) {
                runCatching {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    context.startActivity(intent)
                }
                return ActionOutcome(true, "Dạ em chuyển lại ${target.second} ngay ạ!", shouldAutoMinimize = true)
            }
        }
        val acc = OxproAccessibilityService.instance
        if (acc != null) {
            acc.performRecentsAction()
            return ActionOutcome(true, "Em mở nhanh danh sách app gần đây để anh chọn ạ!", shouldAutoMinimize = true)
        }
        return ActionOutcome(false, "Chưa có ứng dụng trước đó để chuyển lại ạ.")
    }

    /**
     * Đóng sạch các ứng dụng chạy nền (tự bảo vệ Fadil-HUD, Launcher và ứng dụng gọi điện).
     */
    fun closeAllRunningApps(context: Context): ActionOutcome {
        runCatching { FrozenZingHiddenPlayer.stop() }
        runCatching { HiddenMusicPlayer.stop() }
        val amAudio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        runCatching {
            amAudio?.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_STOP))
            amAudio?.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_STOP))
        }
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        var closedCount = 0
        runCatching {
            val recent = OxproAccessibilityService.getRecentAppsSnapshot(10)
            for ((pkg, _) in recent) {
                if (pkg == context.packageName || PROTECTED_PACKAGES.contains(pkg) || isLauncherPackage(context, pkg)) continue
                if (pkg.contains("dialer") || pkg.contains("telecom") || pkg.contains("phone")) continue
                runCatching { am?.killBackgroundProcesses(pkg) }
                for (action in listOf("com.syu.ms.kill_app", "com.fyt.kill_app")) {
                    runCatching { context.sendBroadcast(Intent(action).putExtra("package", pkg).putExtra("pkg", pkg)) }
                }
                closedCount++
            }
        }
        for (cleanAction in listOf("com.syu.ms.clean", "com.fyt.clean", "com.syu.onekeyclean")) {
            runCatching { context.sendBroadcast(Intent(cleanAction)) }
        }
        val accCleared = OxproAccessibilityService.instance?.clearAllRecentAppsViaRecents() == true
        if (!accCleared) {
            CarAppLauncher.goHome(context)
        }
        mainHandler.postDelayed({
            OxproAccessibilityService.instance?.dismissAllFloatingWidgetsOnHome(PROTECTED_PACKAGES)
        }, 900L)
        mainHandler.postDelayed({
            OxproAccessibilityService.instance?.dismissAllFloatingWidgetsOnHome(PROTECTED_PACKAGES)
        }, 1_800L)
        val ramRes = cleanHeadUnitRam(context)
        val msg = when {
            accCleared -> "Dạ em đang xóa toàn bộ ứng dụng đang chạy và dọn RAM trên đầu xe rồi ạ!"
            closedCount > 0 -> "Dạ em đã đóng $closedCount ứng dụng nền và đưa về màn hình chính rồi ạ! ${ramRes.spokenReply}"
            else -> "Dạ em đã đưa về màn hình chính và dọn ứng dụng chạy nền rồi ạ! Bật thêm Trợ năng Fadil-HUD nếu bạn muốn xóa sạch thẻ đa nhiệm."
        }
        return ActionOutcome(true, msg, shouldAutoMinimize = true)
    }

    /**
     * Tắt Camera 360 chuẩn đầu OXPRO/FYT (gửi broadcast đóng AVM + Back + đóng tiến trình nếu có).
     */
    fun closeCamera360(context: Context): ActionOutcome {
        com.fadil.obdhud.obd.FytSyuCanbusBridge.exitCamera360Ipc()
        for (action in listOf(
            "com.syu.avm.close", "com.syu.avm.exit", "com.syu.camera360.close",
            "com.syu.camera360.exit", "com.fyt.avm.close", "com.android.avm.close", "com.xyauto.avm.close"
        )) {
            runCatching { context.sendBroadcast(Intent(action)) }
        }
        val acc = OxproAccessibilityService.instance
        if (acc != null) {
            acc.clickCamera360ExitButton()
            acc.performBackAction()
        } else {
            CarAppLauncher.goHome(context)
        }
        CarAppLauncher.resolveAppBySpokenName(context, "camera 360")?.let { (pkg, _) ->
            runCatching {
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                am?.killBackgroundProcesses(pkg)
            }
        }
        return ActionOutcome(true, "Dạ em đã tắt Camera 360 rồi ạ!", shouldAutoMinimize = true)
    }

    /**
     * Dọn RAM an toàn cho đầu OXPRO (dừng các tiến trình nền không thiết yếu, giữ nguyên Fadil-HUD & launcher).
     */
    fun cleanHeadUnitRam(context: Context): ActionOutcome {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return ActionOutcome(false, "Chưa đọc được bộ nhớ RAM của đầu màn hình ạ.")

        val beforeInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(beforeInfo)
        val beforeAvailMb = beforeInfo.availMem / (1024L * 1024L)

        var killedCount = 0
        runCatching {
            val installed = context.packageManager.getInstalledApplications(0)
            for (app in installed) {
                val pkg = app.packageName
                if (pkg == context.packageName || PROTECTED_PACKAGES.contains(pkg) || isLauncherPackage(context, pkg)) continue
                if (pkg.startsWith("com.android.") || pkg.startsWith("com.google.android.gms")) continue
                runCatching {
                    am.killBackgroundProcesses(pkg)
                    killedCount++
                }
            }
        }
        runCatching { context.sendBroadcast(Intent("com.syu.ms.clean_memory")) }
        OxproAccessibilityService.instance?.clickQuickSettingsTile(listOf("Dọn bộ nhớ", "Clean", "Boost"), closeShadeAfter = true)

        val afterInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(afterInfo)
        val afterAvailMb = afterInfo.availMem / (1024L * 1024L)
        val totalMb = (afterInfo.totalMem / (1024L * 1024L)).coerceAtLeast(1L)
        val freePct = kotlin.math.round((afterAvailMb * 100.0) / totalMb.toDouble()).toInt().coerceIn(0, 100)
        val gained = (afterAvailMb - beforeAvailMb).coerceAtLeast(0L)
        val extra = if (gained >= 15L) ", giải phóng thêm khoảng $gained mê-ga-bai" else ""

        return ActionOutcome(
            true,
            "Em đã dọn tiến trình nền cho đầu OXPRO xong$extra, RAM trống hiện đạt $freePct phần trăm (${afterAvailMb} mê) ạ!"
        )
    }

    /**
     * Chỉnh độ sáng màn hình chính xác theo phần trăm (0..100%).
     */
    fun setScreenBrightnessPercent(context: Context, percent: Int): ActionOutcome {
        val clamped = percent.coerceIn(5, 100)
        val acc = OxproAccessibilityService.instance
        val canWrite = hasWriteSettingsPermission(context)
        if (!canWrite && acc == null) {
            return ActionOutcome(
                false,
                "Để em chỉnh độ sáng màn hình OXPRO, anh bật Trợ năng Fadil-HUD hoặc cấp quyền Thay đổi cài đặt hệ thống trong Cài đặt giúp em nhé!"
            )
        }
        if (canWrite) {
            runCatching {
                Settings.System.putInt(
                    context.contentResolver,
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                )
                val val255 = kotlin.math.round((clamped * 255f) / 100f).toInt().coerceIn(10, 255)
                Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, val255)
            }
        }
        // Gửi thêm broadcast độ sáng của đầu Topway/FYT + ưu tiên IPC MCU + kéo trực tiếp thanh trượt độ sáng OXPRO qua Trợ năng
        for (action in listOf("com.ts.MainUI.BACKLIGHT", "com.syu.ms.brightness", "com.fyt.brightness")) {
            runCatching { context.sendBroadcast(Intent(action).putExtra("brightness", clamped)) }
        }
        if (!FytSyuCanbusBridge.isConnected) {
            runCatching { FytSyuCanbusBridge.connect(context) }
        }
        if (FytSyuCanbusBridge.setMcuBrightnessIpc(clamped)) {
            OxproAccessibilityService.recordAppliedBrightnessPct(clamped)
            return ActionOutcome(true, "Dạ em đã chỉnh thẳng độ sáng MCU màn hình OXPRO về mức $clamped phần trăm ạ!")
        }
        if (acc != null) {
            acc.setQuickSettingsBrightnessPercent(clamped)
            return ActionOutcome(true, "Dạ em đang kéo thanh độ sáng màn hình OXPRO về mức $clamped phần trăm ạ!")
        }
        return ActionOutcome(
            true,
            "Em đã gửi lệnh độ sáng $clamped phần trăm cho hệ thống. Nếu màn OXPRO chưa đổi sáng, anh bật Trợ năng Fadil-HUD trong Cài đặt để em kéo trực tiếp thanh độ sáng phần cứng nhé!"
        )
    }

    /**
     * Tắt màn hình (ưu tiên bấm nút "Tắt màn hình" gốc trên thanh điều khiển nhanh OXPRO X360).
     */
    fun turnOffScreen(context: Context): ActionOutcome {
        val acc = OxproAccessibilityService.instance
        if (acc != null && acc.clickQuickSettingsTile(listOf("Tắt màn hình", "Screen off"), closeShadeAfter = false)) {
            return ActionOutcome(true, "Dạ em tắt màn hình OXPRO ngay để đỡ chói mắt ạ!")
        }
        if (acc != null && acc.performLockScreenAction()) {
            return ActionOutcome(true, "Dạ em đã tắt màn hình OXPRO ngay lập tức qua Trợ năng rồi ạ!")
        }
        if (isDeviceAdminEnabled(context)) {
            val locked = runCatching {
                val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
                dpm?.lockNow()
                dpm != null
            }.getOrDefault(false)
            if (locked) {
                return ActionOutcome(true, "Dạ em đã tắt màn hình OXPRO ngay lập tức rồi ạ!")
            }
        }
        for (action in listOf("com.syu.ms.screen_off", "com.fyt.screen.off", "com.xyauto.screen.off", "android.intent.action.SCREEN_OFF_CAR")) {
            runCatching { context.sendBroadcast(Intent(action)) }
        }
        if (hasWriteSettingsPermission(context)) {
            runCatching {
                Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 8)
            }
        }
        return ActionOutcome(true, "Đã gửi lệnh tắt sáng màn hình OXPRO để đỡ chói mắt rồi ạ!")
    }

    /**
     * Bật/tắt chế độ Bảo vệ mắt gốc trên thanh điều khiển nhanh đầu OXPRO X360.
     */
    fun toggleEyeProtection(context: Context): ActionOutcome {
        val acc = OxproAccessibilityService.instance
            ?: return ActionOutcome(false, "Để bật tắt chế độ Bảo vệ mắt trên đầu OXPRO, anh bật Trợ năng Fadil-HUD trong Cài đặt giúp em nhé!")
        val ok = acc.clickQuickSettingsTile(listOf("Bảo vệ mắt", "Eye protection"), closeShadeAfter = true)
        return if (ok) {
            ActionOutcome(true, "Dạ em đã chuyển chế độ Bảo vệ mắt trên đầu OXPRO rồi ạ!", shouldAutoMinimize = true)
        } else {
            ActionOutcome(false, "Chưa bấm được nút Bảo vệ mắt trên thanh điều khiển nhanh ạ.")
        }
    }

    /**
     * Chỉnh âm lượng media chính xác theo phần trăm (0..100%).
     */
    fun setMediaVolumePercent(context: Context, percent: Int): ActionOutcome {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return ActionOutcome(false, "Không truy cập được bộ âm thanh đầu xe ạ.")
        val clamped = percent.coerceIn(0, 100)
        val mcuMax = OxproAccessibilityService.lastKnownMcuMax.coerceIn(10, 100)
        val mcuVol = kotlin.math.round((clamped * mcuMax) / 100f).toInt().coerceIn(0, mcuMax)
        val acc = OxproAccessibilityService.instance
        val mcuBefore = FytSyuCanbusBridge.liveMcuVolume ?: acc?.readStatusBarVolume()

        // 1. Luôn ưu tiên chỉnh thẳng loa MCU qua cầu IPC FYT/SYU trước (không phụ thuộc Android STREAM_MUSIC)
        if (!FytSyuCanbusBridge.isConnected) {
            runCatching { FytSyuCanbusBridge.connect(context) }
        }
        val ipcOk = FytSyuCanbusBridge.setMcuVolumeIpc(mcuVol)

        // 2. Đồng bộ cả Android STREAM_MUSIC (làm tròn chuẩn) + broadcast FYT/Topway
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val target = kotlin.math.round((max * clamped) / 100f).toInt().coerceIn(0, max)
        runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI) }
        for (action in listOf("com.syu.ms.volume", "com.fyt.volume", "com.ts.MainUI.VOLUME")) {
            runCatching { context.sendBroadcast(Intent(action).putExtra("volume", mcuVol).putExtra("percent", clamped)) }
        }
        if (ipcOk) {
            return ActionOutcome(true, "Dạ em đã chỉnh âm lượng loa OXPRO về mức $mcuVol trên $mcuMax ($clamped phần trăm) ạ!")
        }

        val curEst = mcuBefore ?: kotlin.math.round(
            am.getStreamVolume(AudioManager.STREAM_MUSIC) * mcuMax.toFloat() / max.toFloat()
        ).toInt()
        val delta = mcuVol - curEst
        val touched = acc?.setMcuVolumeViaStatusBar(
            targetLevel = mcuVol,
            isRaise = delta >= 0,
            steps = kotlin.math.abs(delta).coerceIn(1, 10),
            targetPercent = clamped
        ) == true
        if (touched) {
            return ActionOutcome(true, "Dạ em đã kéo thanh âm lượng đầu OXPRO về mức $clamped phần trăm ($mcuVol trên $mcuMax) ạ!")
        }
        val actualPct = kotlin.math.round((target * 100f) / max.toFloat()).toInt().coerceIn(0, 100)
        return ActionOutcome(true, "Dạ em đã chỉnh âm lượng về mức $target trên $max ($actualPct phần trăm) ạ!")
    }

    fun setMediaMute(context: Context, mute: Boolean): ActionOutcome {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return ActionOutcome(false, "Không truy cập được bộ âm thanh đầu xe ạ.")
        am.adjustStreamVolume(
            AudioManager.STREAM_MUSIC,
            if (mute) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE,
            0
        )
        runCatching {
            val code = KeyEvent.KEYCODE_VOLUME_MUTE
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        }
        FytSyuCanbusBridge.setMcuMuteIpc(mute)
        for (action in listOf("com.syu.ms.mute", "com.fyt.mute", "com.ts.MainUI.MUTE")) {
            runCatching { context.sendBroadcast(Intent(action).putExtra("mute", mute)) }
        }
        if (mute && !FytSyuCanbusBridge.isConnected) {
            OxproAccessibilityService.instance?.setMcuVolumeViaStatusBar(targetLevel = 0, isRaise = false, steps = 0)
        }
        return ActionOutcome(true, if (mute) "Đã tắt tiếng nhạc trên đầu xe ạ." else "Đã mở lại tiếng nhạc rồi ạ!")
    }

    /**
     * Báo cáo đầy đủ tình trạng đầu OXPRO (ứng dụng đang mở, RAM, CPU, độ sáng, âm lượng, Wi-Fi, Bluetooth, GPS).
     */
    fun buildFullOxproStatusReply(context: Context, telemetry: TelemetryData?): String {
        val parts = mutableListOf<String>()

        val fg = getCurrentForegroundApp(context)
        if (fg != null) {
            parts.add("Màn hình đang mở ${fg.second}")
        }
        OxproNotificationListenerService.getActiveMediaSummary(context)?.let { nowPlaying ->
            parts.add("đang phát $nowPlaying")
        }

        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        if (am != null) {
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            val availMb = mi.availMem / (1024L * 1024L)
            val totalMb = (mi.totalMem / (1024L * 1024L)).coerceAtLeast(1L)
            val freePct = ((availMb * 100L) / totalMb).toInt().coerceIn(0, 100)
            parts.add("RAM trống $freePct phần trăm ($availMb mê)")
        } else {
            telemetry?.freeRamPct?.let { parts.add("RAM trống $it phần trăm") }
        }

        telemetry?.headUnitTempC?.let { parts.add("nhiệt độ chip OXPRO $it độ C") }

        val mcuVol = FytSyuCanbusBridge.liveMcuVolume ?: OxproAccessibilityService.instance?.readStatusBarVolume()
        if (mcuVol != null) {
            val mcuMax = OxproAccessibilityService.lastKnownMcuMax.coerceIn(10, 100)
            val mcuPct = kotlin.math.round((mcuVol * 100f) / mcuMax.toFloat()).toInt().coerceIn(0, 100)
            parts.add("âm lượng loa đầu xe mức $mcuVol trên $mcuMax ($mcuPct phần trăm)")
        } else {
            val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (audio != null) {
                val maxV = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                val curV = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                val volPct = kotlin.math.round((curV * 100f) / maxV.toFloat()).toInt().coerceIn(0, 100)
                parts.add("âm lượng $volPct phần trăm")
            }
        }

        val syncedBr = OxproAccessibilityService.lastAppliedBrightnessPct
        if (syncedBr != null) {
            parts.add("độ sáng $syncedBr phần trăm")
        } else {
            runCatching {
                val br = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, -1)
                if (br >= 0) {
                    val brPct = (br * 100 / 255).coerceIn(1, 100)
                    parts.add("độ sáng $brPct phần trăm")
                }
            }
        }

        val btOn = runCatching {
            val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter: BluetoothAdapter? = bm?.adapter
            adapter?.isEnabled == true
        }.getOrDefault(false)
        parts.add(if (btOn) "Bluetooth đang bật" else "Bluetooth đang tắt")

        if (telemetry?.isOnline == true) {
            val bars = telemetry.wifiLevel.coerceIn(0, 4)
            val opName = if (hasReadPhoneStatePermission(context)) {
                runCatching {
                    (context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager)
                        ?.networkOperatorName?.trim().orEmpty()
                }.getOrDefault("")
            } else ""
            val opSuffix = if (opName.isNotBlank()) " ($opName)" else ""
            parts.add("mạng đang kết nối $bars trên 4 vạch$opSuffix")
        } else {
            parts.add("chưa có kết nối mạng")
        }

        return parts.joinToString(", ") + "."
    }

    /**
     * Tóm tắt ngắn gọn ngữ cảnh đầu OXPRO để nạp vào AI Gemini (biết ngay app đang mở, nhạc, RAM, âm lượng, độ sáng).
     */
    fun buildCompactContextForAi(context: Context): String {
        val items = mutableListOf<String>()
        getCurrentForegroundApp(context)?.let { items.add("đang mở app ${it.second}") }
        OxproNotificationListenerService.getActiveMediaSummary(context)?.let { items.add("đang phát $it") }
        val recent = getRecentAppsLabels(context, 4)
        if (recent.size > 1) {
            items.add("app gần đây: ${recent.drop(1).joinToString(", ")}")
        }
        val mcuVol = com.fadil.obdhud.obd.FytSyuCanbusBridge.liveMcuVolume
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (mcuVol != null) {
            val mcuMax = OxproAccessibilityService.lastKnownMcuMax.coerceIn(10, 100)
            val volPct = kotlin.math.round((mcuVol * 100f) / mcuMax.toFloat()).toInt().coerceIn(0, 100)
            items.add("âm lượng loa MCU $mcuVol/$mcuMax ($volPct%)")
            if (audio?.isMusicActive == true) items.add("đang phát nhạc")
        } else if (audio != null) {
            val maxV = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val volPct = kotlin.math.round((audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f) / maxV.toFloat()).toInt().coerceIn(0, 100)
            items.add("âm lượng $volPct%")
            if (audio.isMusicActive) items.add("đang phát nhạc")
        }
        runCatching {
            val bRaw = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, -1)
            if (bRaw >= 0) {
                val bPct = kotlin.math.round((bRaw * 100f) / 255f).toInt().coerceIn(0, 100)
                items.add("độ sáng màn hình $bPct%")
            }
        }
        val acc = OxproAccessibilityService.instance
        if (acc != null) {
            items.add("Trợ năng OXPRO đã bật (có thể đóng hẳn app, chia đôi màn hình, bấm nút)")
        }
        return items.joinToString(", ")
    }

    data class AiContextIntent(
        val needsAppControl: Boolean,
        val needsVehicleTech: Boolean,
        val needsLocationOrWeather: Boolean,
        val needsDocsOrReminder: Boolean,
        val needsMemory: Boolean
    )

    private val APP_CTRL_CUES = listOf(
        "mở", "đóng", "tắt", "chuyển", "ứng dụng", "app", "nhạc", "bài", "hát",
        "youtube", "zing", "vietmap", "bản đồ", "camera", "cam ", "360", "loa", "âm lượng",
        "to lên", "nhỏ đi", "sáng", "tối", "chói", "màn hình", "home", "quay về", "ram",
        "chia đôi", "cập nhật", "phiên bản", "led", "đèn viền", "đang phát"
    )
    private val VEHICLE_TECH_CUES = listOf(
        "xe", "xăng", "dầu", "nhớt", "lốp", "bánh", "nước", "nhiệt", "ắc quy", "bình",
        "đèn báo", "lỗi", "rung", "giật", "máy", "hộp số", "cvt", "vòng tua", "rpm",
        "tốc độ", "cửa", "cốp", "dây an toàn", "chuyến", "km", "eco", "tiêu thụ",
        "đèo", "dốc", "phanh", "sửa", "gara", "bảo dưỡng", "obd",
        "cảm biến", "thông số", "giải thích", "điện áp", "bướm ga", "khí nạp", "họng ga",
        "maf", "map", "stft", "ltft", "hòa khí", "oxy", "o2", "xúc tác", "catalyst",
        "quạt", "két nước", "bỏ máy", "misfire", "đánh lửa", "baro", "khí quyển",
        "evap", "hơi xăng", "knock", "gõ máy", "xóa lỗi", "tầm chạy", "còn đi được",
        "trung bình", "điều hòa", "gas", "tải", "0131", "0130", "013c", "22005c"
    )
    private val LOC_WEATHER_CUES = listOf(
        "ở đâu", "đường", "gần", "quanh", "tìm", "chỉ đường", "dẫn đường", "đi ", "tới ", "đến ", "về ",
        "nhà", "cơ quan", "xăng", "quán", "ăn", "uống", "cà phê", "cafe", "gara", "bệnh viện",
        "thuốc", "atm", "khách sạn", "siêu thị", "chợ", "thời tiết", "mưa", "nắng", "lạnh",
        "nóng", "nhiệt độ", "mấy độ", "gió", "sương", "hướng", "cao độ"
    )
    private val DOCS_REMINDER_CUES = listOf(
        "đăng kiểm", "bảo hiểm", "giấy tờ", "hạn", "nhắc", "lịch", "dặn", "ghi chú",
        "nhớ", "thay dầu", "bảo dưỡng", "nhà", "cơ quan"
    )
    private val MEMORY_CUES = listOf(
        "thích", "ghét", "nhớ", "dặn", "ghi chú", "tên", "quên", "hôm qua", "hôm trước",
        "lần trước", "gần đây", "ăn gì", "uống gì", "nghe gì", "đi đâu", "chọn giúp"
    )

    /**
     * Phân loại nhanh ý định câu nói (0ms, offline) để chỉ bơm các khối ngữ cảnh liên quan vào AI,
     * giúp tiết kiệm 40-50% token API mà vẫn giữ đầy đủ 100% thông tin đúng lúc cần.
     */
    fun classifyAiContextIntent(userSpoken: String): AiContextIntent {
        val low = userSpoken.lowercase(Locale.ROOT)
        return AiContextIntent(
            needsAppControl = APP_CTRL_CUES.any { low.contains(it) },
            needsVehicleTech = VEHICLE_TECH_CUES.any { low.contains(it) },
            needsLocationOrWeather = LOC_WEATHER_CUES.any { low.contains(it) },
            needsDocsOrReminder = DOCS_REMINDER_CUES.any { low.contains(it) },
            needsMemory = MEMORY_CUES.any { low.contains(it) }
        )
    }

    /**
     * Ảnh chụp dữ liệu sống có lọc theo ngữ cảnh (Dynamic Context Gating):
     * - Cảnh báo an toàn (cửa mở, dây an toàn, số lùi R, cảnh báo đang bật) LUÔN được giữ.
     * - Các thông số chuyên sâu khác chỉ bơm khi câu nói liên quan để tiết kiệm token API.
     */
    fun buildExtendedLiveSnapshotForAi(
        context: Context,
        prefs: com.fadil.obdhud.data.PrefsManager,
        telemetry: com.fadil.obdhud.data.TelemetryData?,
        intent: AiContextIntent? = null
    ): String {
        val parts = mutableListOf<String>()
        val incLoc = intent == null || intent.needsLocationOrWeather || intent.needsVehicleTech
        val incTech = intent == null || intent.needsVehicleTech || intent.needsAppControl
        val incDocs = intent == null || intent.needsDocsOrReminder || intent.needsLocationOrWeather
        if (telemetry != null) {
            if (telemetry.openDoorsSummary.isNotBlank()) {
                parts.add("CẢNH BÁO CỬA MỞ: ${telemetry.openDoorsSummary}")
            } else if (telemetry.doorAjar == true) {
                parts.add("CẢNH BÁO: có cửa xe chưa đóng kín")
            }
            if (telemetry.seatbeltUnbuckled == true) {
                parts.add("chưa thắt dây an toàn")
            }
            if (telemetry.activeAlertText.isNotBlank()) {
                parts.add("cảnh báo hiện tại: ${telemetry.activeAlertText}")
            }
            if (incLoc) {
                if (telemetry.headingVi.isNotBlank()) parts.add("hướng ${telemetry.headingVi}")
                telemetry.slopePct?.takeIf { kotlin.math.abs(it) >= 2.0 }?.let {
                    parts.add(String.format(Locale.US, "độ dốc %.1f%%", it))
                }
            }
            if (incTech) {
                telemetry.instantFuelLPer100Km?.takeIf { it > 0.5 && it < 40.0 }?.let {
                    parts.add(String.format(Locale.US, "tiêu thụ %.1f L/100km", it))
                }
                if (telemetry.tripFuelLiters >= 0.1) {
                    val vndStr = if (telemetry.tripFuelCostVnd >= 1000L) " (~${telemetry.tripFuelCostVnd / 1000L}k)" else ""
                    parts.add(String.format(Locale.US, "xăng chuyến %.2fL%s", telemetry.tripFuelLiters, vndStr))
                }
                telemetry.headUnitTempC?.let { parts.add("nhiệt độ đầu OXPRO ${it}°C") }
                telemetry.freeRamPct?.let { parts.add("RAM trống ${it}%") }
                if (telemetry.isOxproStandalone) {
                    parts.add("đang chạy chế độ OXPRO GPS độc lập (chưa cắm OBD2)")
                } else {
                    val fullObd = com.fadil.obdhud.obd.ObdSensorCatalog.buildFullAiTelemetrySummary(telemetry)
                    if (fullObd.isNotBlank()) {
                        parts.add("27 cảm biến OBD2 sống: [$fullObd]")
                    }
                }
            }
        }
        if (com.fadil.obdhud.obd.FytSyuCanbusBridge.liveReverseState == true) {
            parts.add("đang cài số lùi R")
        }
        if (incDocs) {
            val insp = prefs.inspectionDueDate.trim()
            if (insp.isNotBlank()) parts.add("hạn đăng kiểm $insp")
            val ins = prefs.insuranceDueDate.trim()
            if (ins.isNotBlank()) parts.add("hạn bảo hiểm $ins")
            val savedPlaces = mutableListOf<String>()
            if (!prefs.savedHomeLat.isNaN() && !prefs.savedHomeLon.isNaN()) savedPlaces.add("Nhà")
            if (!prefs.savedWorkLat.isNaN() && !prefs.savedWorkLon.isNaN()) savedPlaces.add("Cơ quan")
            if (savedPlaces.isNotEmpty()) parts.add("đã lưu tọa độ ${savedPlaces.joinToString(" & ")}")
        }
        return parts.joinToString(", ")
    }
}
