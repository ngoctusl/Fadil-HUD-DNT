package com.fadil.obdhud.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.fadil.obdhud.assistant.CarAppLauncher
import com.fadil.obdhud.data.PrefsManager
import java.util.Locale

/**
 * Dịch vụ Trợ năng chuyên dụng cho đầu Android ô tô OXPRO X360 (FYT/UIS7862):
 * - Nhận biết tức thì (<50ms) ứng dụng nào đang mở trên màn hình & lịch sử app gần đây.
 * - Hỗ trợ đóng hẳn (Buộc dừng / Force Stop) bất kỳ ứng dụng nào theo lệnh giọng nói mà không cần root.
 * - Thực thi các thao tác hệ thống: Quay lại, Trang chủ, Đa nhiệm, Chia đôi màn hình, Thông báo, Chụp màn hình.
 * - Đọc tóm tắt nội dung đang hiện trên màn hình và bấm nút trên màn hình bằng giọng nói (VD: "Bỏ qua quảng cáo").
 */
class OxproAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs by lazy { PrefsManager(this) }

    override fun onServiceConnected() {
        runCatching {
            super.onServiceConnected()
            instance = this
            isConnected = true
            if (ObdForegroundService.isRunning) {
                mainHandler.postDelayed({
                    runCatching { ObdForegroundService.activeInstance?.refreshOverlayWindowLayerNow() }
                }, 250L)
            }
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        mainHandler.removeCallbacksAndMessages(null)
        if (instance === this) {
            instance = null
        }
        isConnected = false
        clearForceStopState()
        if (ObdForegroundService.isRunning) {
            ObdForegroundService.activeInstance?.refreshOverlayWindowLayerNow()
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        if (instance === this) {
            instance = null
        }
        isConnected = false
        clearForceStopState()
        if (ObdForegroundService.isRunning) {
            ObdForegroundService.activeInstance?.refreshOverlayWindowLayerNow()
        }
        super.onDestroy()
    }

    private var lastSwcPttTriggerMs = 0L
    private var lastKikiInterceptMs = 0L
    private var lastVietmapRaiseMs = 0L
    private var lastForegroundWasVietmap = false

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        return runCatching {
            onKeyEventInternal(event)
        }.getOrElse { super.onKeyEvent(event) }
    }

    private fun onKeyEventInternal(event: KeyEvent?): Boolean {
        if (event != null && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            val code = event.keyCode
            val keyName = runCatching { KeyEvent.keyCodeToString(code) }.getOrDefault("KEY_$code")
            lastDetectedKeyCode = code
            lastDetectedKeyName = keyName
            lastDetectedKeyMs = System.currentTimeMillis()

            if (isLearningSteeringKey) {
                val ignored = code == KeyEvent.KEYCODE_BACK ||
                    code == KeyEvent.KEYCODE_HOME ||
                    code == KeyEvent.KEYCODE_VOLUME_UP ||
                    code == KeyEvent.KEYCODE_VOLUME_DOWN ||
                    code == KeyEvent.KEYCODE_POWER
                if (!ignored) {
                    isLearningSteeringKey = false
                    runCatching { com.fadil.obdhud.data.PrefsManager(this).customSteeringVoiceKeyCode = code }
                    onSteeringKeyLearned?.invoke(code, keyName)
                    return true
                }
            }

            val customKey = runCatching { com.fadil.obdhud.data.PrefsManager(this).customSteeringVoiceKeyCode }.getOrDefault(0)
            val isVoiceKey = code == KeyEvent.KEYCODE_VOICE_ASSIST ||
                code == KeyEvent.KEYCODE_ASSIST ||
                code == KeyEvent.KEYCODE_SEARCH ||
                (customKey > 0 && code == customKey)
            if (isVoiceKey) {
                val now = System.currentTimeMillis()
                if (now - lastSwcPttTriggerMs >= 800L) {
                    lastSwcPttTriggerMs = now
                    runCatching {
                        val intent = Intent(this, ObdForegroundService::class.java)
                            .setAction(ObdForegroundService.ACTION_PUSH_TO_TALK)
                        startService(intent)
                    }
                }
                return true
            }
        }
        return super.onKeyEvent(event)
    }

    override fun onInterrupt() {
        // Không cần xử lý đặc biệt
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        runCatching { onAccessibilityEventInternal(event) }
    }

    private fun onAccessibilityEventInternal(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString()?.trim().orEmpty()
        if (pkg.isBlank()) return

        val evType = event.eventType
        val activeForceStop = pendingForceStopPkg
        // Fast-path: bỏ qua ngay các sự kiện thay đổi nội dung UI dày đặc khi không cần Force-Stop và không phải YouTube
        if (activeForceStop == null && evType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && !YOUTUBE_PACKAGES.contains(pkg)) {
            return
        }

        // 0. Chặn đè Kiki Auto khi bấm nút vô lăng trên đầu OXPRO -> thu Kiki xuống & mở mic Fadil-HUD chạy ngầm
        val now = System.currentTimeMillis()
        if (evType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val lowPkg = pkg.lowercase(Locale.ROOT)
            val isKikiPkg = lowPkg == "com.zalo.kiki" ||
                lowPkg == "vn.kiki.auto" ||
                lowPkg == "com.zing.kiki" ||
                lowPkg.contains(".kiki")
            if (isKikiPkg && now - lastKikiInterceptMs >= 2_500L) {
                val shouldIntercept = runCatching { com.fadil.obdhud.data.PrefsManager(this).interceptKikiOnSteeringEnabled }.getOrDefault(true)
                if (shouldIntercept) {
                    lastKikiInterceptMs = now
                    runCatching { performGlobalAction(GLOBAL_ACTION_BACK) }
                    mainHandler.postDelayed({
                        runCatching {
                            val ptt = Intent(this, ObdForegroundService::class.java)
                                .setAction(ObdForegroundService.ACTION_PUSH_TO_TALK)
                            startService(ptt)
                        }
                    }, 180L)
                    return
                }
            }

            // Tự động đẩy HUD lên trên cùng khi VietMap Live vừa mở hoặc vừa thu gọn thành bong bóng nổi
            val isVietmapPkg = lowPkg.contains("vietmap")
            val isSelfPkg = lowPkg == packageName.lowercase(Locale.ROOT)
            if (!isSelfPkg && (isVietmapPkg || lastForegroundWasVietmap)) {
                lastForegroundWasVietmap = isVietmapPkg
                if (ObdForegroundService.isRunning && prefs.overlayOnTopOfVietmapEnabled && now - lastVietmapRaiseMs >= 1_500L) {
                    lastVietmapRaiseMs = now
                    mainHandler.postDelayed({
                        ObdForegroundService.activeInstance?.bringOverlayToFrontForVietmap()
                    }, 450L)
                }
            }
        }

        // 1. Luồng tự động bấm "Buộc dừng" -> "OK" khi người dùng ra lệnh tắt hẳn 1 app
        if (activeForceStop != null) {
            if (now > pendingForceStopExpireMs) {
                clearForceStopState()
            } else if (
                pkg == "com.android.settings" ||
                pkg.contains("settings") ||
                (pendingForceStopStage == 2 && (pkg == "android" || evType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED))
            ) {
                handlePendingForceStopWindow(fromTimer = false)
                return
            }
        }

        // 1A. Thu nhận thông báo / tin nhắn đến trên đầu OXPRO (để đọc rảnh tay khi người lái hỏi "Đọc thông báo")
        if (event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            if (!isIgnoredOverlayOrSystemPackage(pkg)) {
                val rawText = event.text?.mapNotNull { it?.toString()?.trim() }?.filter { it.isNotBlank() }?.joinToString(" - ").orEmpty()
                if (rawText.length >= 3) {
                    val appLabel = CarAppLauncher.getAppLabel(this, pkg)
                    val timeStr = formatTimeHHmm(now)
                    val entry = NotificationItem(appLabel, rawText.take(140), timeStr, now)
                    synchronized(notificationsLock) {
                        // Tránh lưu trùng cùng 1 nội dung liên tiếp trong 15s
                        val dup = recentNotifications.firstOrNull()?.let { it.appLabel == entry.appLabel && it.content == entry.content && now - it.timeMs < 15_000L } == true
                        if (!dup) {
                            recentNotifications.addFirst(entry)
                            while (recentNotifications.size > 8) recentNotifications.removeLast()
                        }
                    }
                }
            }
            return
        }

        // 1B. Tự động bấm "Bỏ qua" / "Bỏ qua quảng cáo" YouTube rảnh tay khi lái xe (rate-limit 650ms, siêu nhẹ)
        if (YOUTUBE_PACKAGES.contains(pkg) && now - lastAutoSkipCheckMs >= 650L && now - lastAutoSkipClickMs >= 1_500L) {
            lastAutoSkipCheckMs = now
            if (prefs.autoSkipYouTubeAdsEnabled) {
                tryAutoSkipYouTubeAd(pkg)
            }
        }

        // 1B2. Tự động đóng hộp thoại treo ứng dụng ANR ("không phản hồi") để không che màn hình khi đang lái xe
        if (evType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && pkg == "android" && now - lastAnrDismissMs >= 2_500L) {
            val clsLow = event.className?.toString()?.lowercase(Locale.ROOT).orEmpty()
            if (clsLow.contains("notresponding") || clsLow.contains("anr") || clsLow.contains("alertdialog")) {
                lastAnrDismissMs = now
                tryAutoDismissAnrDialog()
            }
        }

        // 1C. Bắt popup cảnh báo mở cửa của app Canbus gốc trên đầu OXPRO/FYT/Topway
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && pkg.lowercase(Locale.ROOT).contains("canbus")) {
            val clsLow = event.className?.toString()?.lowercase(Locale.ROOT).orEmpty()
            val txtLow = event.text?.joinToString(" ")?.lowercase(Locale.ROOT).orEmpty()
            if (clsLow.contains("door") || txtLow.contains("cửa") || txtLow.contains("door")) {
                lastCanbusDoorPopupMs = now
            }
        }

        // 2. Ghi nhận ứng dụng đang mở thực sự (bỏ qua SystemUI, bàn phím, overlay HUD của chính mình)
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (!isIgnoredOverlayOrSystemPackage(pkg)) {
                val label = CarAppLauncher.getAppLabel(this, pkg)
                currentForegroundPackage = pkg
                currentForegroundLabel = label
                lastForegroundUpdateMs = now
                synchronized(recentAppsLock) {
                    recentApps.removeAll { it.first == pkg }
                    recentApps.addFirst(pkg to label)
                    while (recentApps.size > 10) {
                        recentApps.removeLast()
                    }
                }
            }
        }
    }

    private var lastAutoSkipCheckMs: Long = 0L
    private var lastAutoSkipClickMs: Long = 0L
    private var lastAnrDismissMs: Long = 0L

    private fun isSkipCountdownText(raw: String): Boolean {
        val t = raw.trim().lowercase(Locale("vi", "VN"))
        if (t.isBlank()) return false
        if (t.any { it.isDigit() }) return true
        return t.contains("sau ") || t.contains("trong ") || t.contains("giây") ||
            t.contains(" in ") || t.contains("sec")
    }

    private fun tryAutoSkipYouTubeAd(eventPkg: String) {
        // Quét đúng cửa sổ YouTube (tránh trường hợp rootInActiveWindow đang trỏ nhầm vào thanh HUD nổi)
        val ytRoot = getAllWindowRoots().firstOrNull { r ->
            val rp = r.packageName?.toString().orEmpty()
            rp == eventPkg || YOUTUBE_PACKAGES.contains(rp)
        } ?: rootInActiveWindow ?: return
        val activePkg = ytRoot.packageName?.toString()?.takeIf { it.isNotBlank() } ?: eventPkg

        // Tầng 1: Quét toàn bộ View ID nút Skip của YouTube bản mới 2025/2026 & bản cũ / TV / ReVanced
        val idSuffixes = listOf(
            "skip_ad_button",
            "modern_skip_ad_button",
            "skip_ad_button_container",
            "skip_ad_button_text",
            "modern_skip_ad_text",
            "skip_ad_button_icon",
            "ad_skip_button"
        )
        for (suffix in idSuffixes) {
            val nodes = runCatching { ytRoot.findAccessibilityNodeInfosByViewId("$activePkg:id/$suffix") }.getOrNull().orEmpty()
            for (found in nodes) {
                if (!found.isEnabled || !found.isVisibleToUser) continue
                val label = ((found.text?.toString().orEmpty()) + " " + (found.contentDescription?.toString().orEmpty())).trim()
                if (isSkipCountdownText(label)) continue
                if (clickNodeOrTapBounds(found)) {
                    lastAutoSkipClickMs = System.currentTimeMillis()
                    return
                }
            }
        }

        // Tầng 2: Quét chữ chuẩn ("Bỏ qua quảng cáo", "Skip ad") VÀ nút rút gọn bản YouTube mới ("Bỏ qua" / "Skip")
        val dm = resources.displayMetrics
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(ytRoot)
        var visited = 0
        while (q.isNotEmpty() && visited < 180) {
            val n = q.removeFirst()
            visited++
            if (n.isEnabled && n.isVisibleToUser) {
                val txt = n.text?.toString()?.trim()?.lowercase(Locale("vi", "VN")).orEmpty()
                val desc = n.contentDescription?.toString()?.trim()?.lowercase(Locale("vi", "VN")).orEmpty()
                val combined = if (txt.isNotBlank()) txt else desc
                if (combined.isNotBlank() && !isSkipCountdownText(combined)) {
                    val isExplicitAdSkip = combined.contains("bỏ qua quảng cáo") ||
                        combined.contains("bo qua quang cao") ||
                        combined.contains("bỏ qua qc") ||
                        combined.contains("skip ad") ||
                        combined.contains("skip ads")
                    val isShortModernSkip = combined == "bỏ qua" || combined == "bo qua" || combined == "skip"
                    if (isExplicitAdSkip) {
                        if (clickNodeOrTapBounds(n)) {
                            lastAutoSkipClickMs = System.currentTimeMillis()
                            return
                        }
                    } else if (isShortModernSkip) {
                        // Nút "Bỏ qua" / "Skip" bản YouTube mới nằm ở nửa phải màn hình (trong khung video player)
                        val r = Rect()
                        n.getBoundsInScreen(r)
                        val inRightHalf = r.width() in 36..(dm.widthPixels / 2) &&
                            r.height() in 24..(dm.heightPixels / 3) &&
                            r.centerX() >= (dm.widthPixels * 0.48f).toInt()
                        if (inRightHalf && clickNodeOrTapBounds(n)) {
                            lastAutoSkipClickMs = System.currentTimeMillis()
                            return
                        }
                    }
                }
            }
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let { q.add(it) }
            }
        }
    }

    private fun isIgnoredOverlayOrSystemPackage(pkg: String): Boolean {
        if (pkg == packageName) return true
        val low = pkg.lowercase(Locale.ROOT)
        return low == "com.android.systemui" ||
            low.contains("inputmethod") ||
            low.contains("keyboard") ||
            low.contains("gboard") ||
            low.contains("labankey") ||
            low == "android"
    }

    /**
     * Khởi chạy quy trình tự động mở Thông tin ứng dụng -> bấm "Buộc dừng" -> xác nhận "OK" -> về màn hình chính.
     */
    fun requestForceStopPackage(targetPkg: String, returnHomeAfter: Boolean = true): Boolean {
        if (targetPkg.isBlank() || targetPkg == packageName) return false
        pendingForceStopPkg = targetPkg
        pendingForceStopStage = 1
        pendingForceStopReturnHome = returnHomeAfter
        pendingForceStopExpireMs = System.currentTimeMillis() + 6_500L
        lastForceStopScanMs = 0L
        pendingForceStopScrolledStage1 = false

        return runCatching {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$targetPkg")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            }
            startActivity(intent)
            mainHandler.postDelayed({ handlePendingForceStopWindow(fromTimer = true) }, 380L)
            mainHandler.postDelayed({ handlePendingForceStopWindow(fromTimer = true) }, 850L)
            mainHandler.postDelayed({ handlePendingForceStopWindow(fromTimer = true) }, 1_400L)
            true
        }.getOrElse {
            clearForceStopState()
            false
        }
    }

    private fun getAllWindowRoots(): List<AccessibilityNodeInfo> {
        val roots = mutableListOf<AccessibilityNodeInfo>()
        rootInActiveWindow?.let { roots.add(it) }
        runCatching {
            windows?.forEach { w ->
                w.root?.let { r ->
                    if (roots.none { it == r }) roots.add(r)
                }
            }
        }
        return roots
    }

    private fun clickNodeOrTapBounds(node: AccessibilityNodeInfo): Boolean {
        if (clickNodeOrParent(node)) return true
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.width() > 6 && rect.height() > 6) {
            dispatchTapAt(rect.centerX().toFloat(), rect.centerY().toFloat())
            return true
        }
        return false
    }

    /**
     * Dành riêng cho ứng dụng Flutter (như Vietmap Live): ưu tiên chạm tọa độ thật (dispatchTapAt)
     * vì ACTION_CLICK trên Flutter Semantics đôi khi trả true nhưng không kích hoạt GestureDetector.
     */
    private fun tapNodeBoundsFirst(node: AccessibilityNodeInfo): Boolean {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.width() > 6 && rect.height() > 6 && rect.centerX() > 0 && rect.centerY() > 0) {
            dispatchTapAt(rect.centerX().toFloat(), rect.centerY().toFloat())
            return true
        }
        return clickNodeOrParent(node)
    }

    private fun handlePendingForceStopWindow(fromTimer: Boolean = false) {
        val target = pendingForceStopPkg ?: return
        val now = System.currentTimeMillis()
        if (now > pendingForceStopExpireMs) {
            val goHome = pendingForceStopReturnHome
            clearForceStopState()
            if (goHome) performGlobalAction(GLOBAL_ACTION_HOME)
            return
        }
        // Chống spam quét/chạm chồng chéo khi Settings bắn TYPE_WINDOW_CONTENT_CHANGED liên tục
        val minInterval = if (fromTimer) 180L else 260L
        if (now - lastForceStopScanMs < minInterval) return
        lastForceStopScanMs = now

        val roots = getAllWindowRoots()
        if (roots.isEmpty()) return

        if (pendingForceStopStage == 1) {
            val forceStopKeywords = listOf(
                "buộc dừng", "buoc dung", "dừng bắt buộc", "dung bat buoc",
                "bắt buộc dừng", "bat buoc dung", "force stop", "dừng ứng dụng",
                "tat ung dung", "buộc đóng", "强行停止", "強行停止"
            )
            var stopNode: AccessibilityNodeInfo? = null
            for (r in roots) {
                stopNode = findNodeByTextKeywords(r, forceStopKeywords)
                    ?: r.findAccessibilityNodeInfosByViewId("com.android.settings:id/button3")?.firstOrNull()
                    ?: r.findAccessibilityNodeInfosByViewId("com.android.settings:id/force_stop_button")?.firstOrNull()
                if (stopNode != null) break
            }
            if (stopNode != null) {
                val parentEnabled = stopNode.parent?.isEnabled ?: true
                if (!stopNode.isEnabled && !parentEnabled) {
                    // Ứng dụng đã tắt sẵn từ trước -> về màn hình chính ngay
                    val goHome = pendingForceStopReturnHome
                    clearForceStopState()
                    if (goHome) {
                        mainHandler.postDelayed({
                            performGlobalAction(GLOBAL_ACTION_HOME)
                            mainHandler.postDelayed({ dismissAppWidgetOnHomeScreen(target) }, 500L)
                            mainHandler.postDelayed({ dismissAppWidgetOnHomeScreen(target) }, 1_300L)
                        }, 150L)
                    } else {
                        mainHandler.postDelayed({ dismissAppWidgetOnHomeScreen(target) }, 300L)
                    }
                    return
                }
                val s1Rect = Rect()
                stopNode.getBoundsInScreen(s1Rect)
                if (clickNodeOrTapBounds(stopNode)) {
                    lastForceStopStage1Bounds = s1Rect
                    pendingForceStopStage = 2
                    lastForceStopScanMs = 0L
                    mainHandler.postDelayed({ handlePendingForceStopWindow(fromTimer = true) }, 320L)
                    mainHandler.postDelayed({ handlePendingForceStopWindow(fromTimer = true) }, 700L)
                    mainHandler.postDelayed({ handlePendingForceStopWindow(fromTimer = true) }, 1_150L)
                }
            } else if (!pendingForceStopScrolledStage1) {
                // Trên màn hình ngang 1280x720, đôi khi nút Buộc dừng nằm hơi khuất -> cuộn nhẹ 1 lần rồi quét lại
                pendingForceStopScrolledStage1 = true
                val dm = resources.displayMetrics
                val w = dm.widthPixels.toFloat().coerceAtLeast(800f)
                val h = dm.heightPixels.toFloat().coerceAtLeast(480f)
                dispatchDrag(w * 0.5f, h * 0.72f, w * 0.5f, h * 0.28f, 220L)
                mainHandler.postDelayed({ handlePendingForceStopWindow(fromTimer = true) }, 360L)
            }
        } else if (pendingForceStopStage == 2) {
            // Quét TẤT CẢ cửa sổ: ưu tiên tuyệt đối android:id/button1 trước để tránh bấm nhầm nút "Buộc dừng" ở nền sau
            var confirmBtn: AccessibilityNodeInfo? = null
            for (r in roots) {
                val b1 = r.findAccessibilityNodeInfosByViewId("android:id/button1")?.firstOrNull()
                if (b1 != null && b1.isEnabled) {
                    confirmBtn = b1
                    break
                }
            }
            if (confirmBtn == null) {
                val confirmKeywords = listOf(
                    "ok", "đồng ý", "dong y", "xác nhận", "xac nhan", "yes", "确定",
                    "buộc dừng", "buoc dung", "dừng bắt buộc", "force stop"
                )
                val s1 = lastForceStopStage1Bounds
                for (r in roots) {
                    val cand = findNodeByTextKeywords(r, confirmKeywords)
                    if (cand != null && cand.isEnabled) {
                        val cRect = Rect()
                        cand.getBoundsInScreen(cRect)
                        if (s1 != null && cRect == s1) continue
                        confirmBtn = cand
                        break
                    }
                }
            }
            if (confirmBtn != null && confirmBtn.isEnabled) {
                if (clickNodeOrTapBounds(confirmBtn)) {
                    val goHome = pendingForceStopReturnHome
                    clearForceStopState()
                    synchronized(recentAppsLock) {
                        recentApps.removeAll { it.first == target }
                    }
                    if (currentForegroundPackage == target) {
                        currentForegroundPackage = ""
                        currentForegroundLabel = ""
                    }
                    if (goHome) {
                        mainHandler.postDelayed({
                            performGlobalAction(GLOBAL_ACTION_HOME)
                            mainHandler.postDelayed({ dismissAppWidgetOnHomeScreen(target) }, 550L)
                            mainHandler.postDelayed({ dismissAppWidgetOnHomeScreen(target) }, 1_400L)
                        }, 220L)
                    } else {
                        mainHandler.postDelayed({ dismissAppWidgetOnHomeScreen(target) }, 350L)
                    }
                }
            }
        }
    }

    private fun clearForceStopState() {
        pendingForceStopPkg = null
        pendingForceStopStage = 0
        pendingForceStopExpireMs = 0L
        lastForceStopStage1Bounds = null
        lastForceStopScanMs = 0L
        pendingForceStopScrolledStage1 = false
    }

    /**
     * Hủy ngay chu trình Force-Stop đang chờ khi người dùng ra lệnh mới (tránh timer cũ bắn Home/OK đè lên lệnh mới).
     */
    fun cancelPendingForceStop() {
        if (pendingForceStopPkg != null || pendingForceStopStage != 0) {
            clearForceStopState()
        }
    }

    /**
     * Khởi chạy Activity trực tiếp từ ngữ cảnh AccessibilityService:
     * Được Android 10–14 miễn chặn Background Activity Launch (BAL) và vượt qua khóa STOP_APP_SWITCHES sau khi đóng app/về Home.
     */

    /**
     * Tìm cửa sổ nổi / PiP / widget ứng dụng đang hiện trên màn hình chính (tránh Fadil-HUD & Launcher).
     */
    fun findActiveFloatingWidgetPackage(protectedPackages: Set<String> = emptySet()): Pair<String, String>? {
        val dm = resources.displayMetrics
        val sw = dm.widthPixels.coerceAtLeast(800)
        val sh = dm.heightPixels.coerceAtLeast(480)
        return runCatching {
            val winList = windows?.sortedByDescending { it.layer }.orEmpty()
            for (w in winList) {
                val root = w.root ?: continue
                val pkg = root.packageName?.toString()?.trim().orEmpty()
                if (pkg.isBlank() || pkg == packageName || isIgnoredOverlayOrSystemPackage(pkg)) continue
                if (protectedPackages.contains(pkg)) continue
                val low = pkg.lowercase(Locale.ROOT)
                if (low.contains("launcher") || low.contains("home") || low == "com.android.settings") continue
                val rect = Rect()
                w.getBoundsInScreen(rect)
                val isPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && w.isInPictureInPictureMode
                val isFloatingBounds = rect.width() in 40..(sw * 90 / 100) || rect.height() in 40..(sh * 90 / 100)
                if (isPip || isFloatingBounds) {
                    return@runCatching pkg to CarAppLauncher.getAppLabel(this, pkg)
                }
            }
            null
        }.getOrNull()
    }

    /**
     * Đóng luôn widget nổi / PiP / khung nhúng trên màn hình chính của một ứng dụng cụ thể.
     * Bảo vệ tuyệt đối Fadil-HUD (com.fadil.obdhud).
     */
    fun dismissAppWidgetOnHomeScreen(targetPkg: String, appLabel: String = ""): Boolean {
        if (targetPkg.isBlank() || targetPkg == packageName) return false

        // 1. Gửi broadcast đóng khung PIP/Widget trên launcher đầu OXPRO/FYT/SYU
        for (action in listOf(
            "com.syu.ms.pip.close",
            "com.fyt.pip.close",
            "com.android.launcher.action.CLOSE_PIP",
            "com.syu.launcher.close_pip",
            "com.oxpro.launcher.close_pip",
            "com.xyauto.pip.close"
        )) {
            runCatching {
                sendBroadcast(Intent(action).putExtra("package", targetPkg).putExtra("pkg", targetPkg))
            }
        }

        val dm = resources.displayMetrics
        val sw = dm.widthPixels.coerceAtLeast(800)
        val sh = dm.heightPixels.coerceAtLeast(480)
        var dismissed = false

        val closeKeywords = listOf(
            "đóng", "dong", "tắt", "tat", "thoát", "thoat",
            "close", "dismiss", "exit", "cancel", "remove",
            "✕", "×", "✖", "x", "关闭", "退出"
        )
        val closeIdHints = listOf("close", "dismiss", "exit", "cancel", "pip_close", "delete", "remove")

        fun findCloseButtonInNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var visited = 0
            while (queue.isNotEmpty() && visited < 160) {
                val n = queue.removeFirst()
                visited++
                val viewId = n.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
                val text = CarAppLauncher.foldVietnamese(n.text?.toString().orEmpty()).trim()
                val desc = CarAppLauncher.foldVietnamese(n.contentDescription?.toString().orEmpty()).trim()
                val idMatch = closeIdHints.any { viewId.contains(it) } && !viewId.contains("disclose")
                val txtMatch = closeKeywords.any { kw ->
                    text == kw || desc == kw || (kw.length >= 3 && (desc.contains(kw) || text.contains(kw)))
                }
                if ((idMatch || txtMatch) && n.isVisibleToUser) {
                    val r = Rect()
                    n.getBoundsInScreen(r)
                    // Nút đóng widget thường nhỏ gọn (không bấm nhầm vào cả khung chứa lớn)
                    if (r.width() in 8..(sw / 3) && r.height() in 8..(sh / 3)) {
                        return n
                    }
                }
                for (i in 0 until n.childCount) {
                    n.getChild(i)?.let { queue.add(it) }
                }
            }
            return null
        }

        val winList = runCatching { windows?.sortedByDescending { it.layer }.orEmpty() }.getOrDefault(emptyList())

        // 2. Quét mọi cửa sổ thuộc đúng targetPkg (PiP, cửa sổ nổi overlay, hoặc ActivityView nhúng trên Home)
        for (w in winList) {
            val root = w.root ?: continue
            val pkg = root.packageName?.toString()?.trim().orEmpty()
            if (pkg != targetPkg) continue
            val rect = Rect()
            w.getBoundsInScreen(rect)
            val isPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && w.isInPictureInPictureMode
            val isFloatingOrEmbedded = isPip || rect.width() < (sw * 92 / 100) || rect.height() < (sh * 92 / 100)
            if (!isFloatingOrEmbedded) continue

            val closeBtn = findCloseButtonInNode(root)
            if (closeBtn != null && tapNodeBoundsFirst(closeBtn)) {
                dismissed = true
                continue
            }

            // Nếu là PiP / cửa sổ nổi chưa lộ nút X: chạm nhẹ để hiện thanh điều khiển PiP, rồi bấm X hoặc kéo xuống đáy để đóng
            if (rect.width() > 30 && rect.height() > 30) {
                val cx = rect.centerX().toFloat().coerceIn(20f, sw - 20f)
                val cy = rect.centerY().toFloat().coerceIn(20f, sh - 20f)
                dispatchTapAt(cx, cy)
                dismissed = true
                mainHandler.postDelayed({
                    var closedAfterTap = false
                    val freshWins = runCatching { windows?.sortedByDescending { it.layer }.orEmpty() }.getOrDefault(emptyList())
                    for (fw in freshWins) {
                        val fRoot = fw.root ?: continue
                        val fPkg = fRoot.packageName?.toString()?.trim().orEmpty()
                        if (fPkg == targetPkg || fPkg == "com.android.systemui") {
                            val sysDismiss = fRoot.findAccessibilityNodeInfosByViewId("com.android.systemui:id/dismiss")?.firstOrNull()
                            val btn = sysDismiss ?: findCloseButtonInNode(fRoot)
                            if (btn != null && tapNodeBoundsFirst(btn)) {
                                closedAfterTap = true
                                break
                            }
                        }
                    }
                    if (!closedAfterTap) {
                        // Kiểm tra xem cửa sổ PiP/widget còn tồn tại không -> kéo xuống vùng đáy giữa màn hình để tắt
                        val stillThere = freshWins.firstOrNull { fw ->
                            fw.root?.packageName?.toString()?.trim() == targetPkg
                        }
                        if (stillThere != null) {
                            val sr = Rect()
                            stillThere.getBoundsInScreen(sr)
                            if (sr.width() in 30..(sw * 90 / 100) || sr.height() in 30..(sh * 90 / 100)) {
                                dispatchDrag(
                                    sr.centerX().toFloat().coerceIn(20f, sw - 20f),
                                    sr.centerY().toFloat().coerceIn(20f, sh - 20f),
                                    sw * 0.5f,
                                    sh * 0.94f,
                                    260L
                                )
                            }
                        }
                    }
                }, 260L)
            }
        }

        // 3. Quét trực tiếp trên màn hình chính (Launcher OXPRO) xem có thẻ widget của ứng dụng này kèm nút đóng không
        if (!dismissed) {
            val resolvedLabel = appLabel.ifBlank { CarAppLauncher.getAppLabel(this, targetPkg) }
            val aliasTokens = buildSet {
                val foldedLbl = CarAppLauncher.foldVietnamese(resolvedLabel).trim()
                if (foldedLbl.length >= 3) add(foldedLbl)
                val pkgLow = targetPkg.lowercase(Locale.ROOT)
                when {
                    pkgLow.contains("vietmap") -> { add("vietmap"); add("vietmap live"); add("ban do") }
                    pkgLow.contains("maps") -> { add("google maps"); add("maps"); add("ban do") }
                    pkgLow.contains("youtube") || pkgLow.contains("smarttube") || pkgLow.contains("revanced") -> { add("youtube"); add("smarttube") }
                    pkgLow.contains("zing") -> { add("zing"); add("zing mp3") }
                    pkgLow.contains("spotify") -> add("spotify")
                    pkgLow.contains("zalo") -> add("zalo")
                }
            }
            if (aliasTokens.isNotEmpty()) {
                for (w in winList) {
                    val root = w.root ?: continue
                    val pkg = root.packageName?.toString()?.trim().orEmpty().lowercase(Locale.ROOT)
                    val isLauncher = pkg.contains("launcher") || pkg.contains("oxpro") || pkg.contains("fyt") || pkg.contains("syu") || pkg.contains("xyauto")
                    if (!isLauncher) continue

                    val queue = ArrayDeque<AccessibilityNodeInfo>()
                    queue.add(root)
                    var visited = 0
                    while (queue.isNotEmpty() && visited < 220 && !dismissed) {
                        val n = queue.removeFirst()
                        visited++
                        val t = CarAppLauncher.foldVietnamese(n.text?.toString().orEmpty())
                        val d = CarAppLauncher.foldVietnamese(n.contentDescription?.toString().orEmpty())
                        val matched = aliasTokens.any { tok -> t.contains(tok) || d.contains(tok) }
                        if (matched) {
                            // Tìm nút đóng trong cùng container widget (tối đa 2 cấp cha)
                            var container: AccessibilityNodeInfo? = n.parent
                            var depth = 0
                            while (container != null && depth < 3) {
                                val cRect = Rect()
                                container.getBoundsInScreen(cRect)
                                // Không tìm lên tới toàn màn hình launcher (tránh bấm nhầm nút hệ thống khác)
                                if (cRect.width() < (sw * 88 / 100) || cRect.height() < (sh * 88 / 100)) {
                                    val cBtn = findCloseButtonInNode(container)
                                    if (cBtn != null && tapNodeBoundsFirst(cBtn)) {
                                        dismissed = true
                                        break
                                    }
                                }
                                container = container.parent
                                depth++
                            }
                        }
                        for (i in 0 until n.childCount) {
                            n.getChild(i)?.let { queue.add(it) }
                        }
                    }
                }
            }
        }
        return dismissed
    }

    /**
     * Đóng toàn bộ widget nổi / PiP của các ứng dụng khác trên màn hình chính (bảo vệ tuyệt đối Fadil-HUD).
     */
    fun dismissAllFloatingWidgetsOnHome(protectedPackages: Set<String> = emptySet()): Int {
        var count = 0
        for (action in listOf(
            "com.syu.ms.pip.close",
            "com.fyt.pip.close",
            "com.android.launcher.action.CLOSE_PIP",
            "com.syu.launcher.close_pip"
        )) {
            runCatching { sendBroadcast(Intent(action)) }
        }
        val dm = resources.displayMetrics
        val sw = dm.widthPixels.coerceAtLeast(800)
        val sh = dm.heightPixels.coerceAtLeast(480)
        val winList = runCatching { windows?.sortedByDescending { it.layer }.orEmpty() }.getOrDefault(emptyList())
        val seenPkgs = mutableSetOf<String>()
        for (w in winList) {
            val root = w.root ?: continue
            val pkg = root.packageName?.toString()?.trim().orEmpty()
            if (pkg.isBlank() || pkg == packageName || seenPkgs.contains(pkg)) continue
            if (isIgnoredOverlayOrSystemPackage(pkg) || protectedPackages.contains(pkg)) continue
            val low = pkg.lowercase(Locale.ROOT)
            if (low.contains("launcher") || low.contains("home") || low == "com.android.settings") continue
            val rect = Rect()
            w.getBoundsInScreen(rect)
            val isPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && w.isInPictureInPictureMode
            val isFloating = isPip || rect.width() < (sw * 92 / 100) || rect.height() < (sh * 92 / 100)
            if (isFloating) {
                seenPkgs.add(pkg)
                if (dismissAppWidgetOnHomeScreen(pkg)) count++
            }
        }
        return count
    }

    fun startActivityFromAccessibility(intent: Intent): Boolean {
        cancelPendingForceStop()
        return runCatching {
            val copy = Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(copy)
            true
        }.getOrDefault(false)
    }

    /**
     * Dự phòng đóng hẳn ứng dụng kiểu vuốt tay người thật: mở Đa nhiệm (Recents) -> vuốt mạnh thẻ ứng dụng lên trên -> về Home.
     */
    fun swipeAwayCurrentAppInRecentsAndGoHome(): Boolean {
        if (!performGlobalAction(GLOBAL_ACTION_RECENTS)) return false
        mainHandler.postDelayed({
            val dm = resources.displayMetrics
            val w = dm.widthPixels.toFloat().coerceAtLeast(800f)
            val h = dm.heightPixels.toFloat().coerceAtLeast(480f)
            dispatchDrag(w * 0.5f, h * 0.62f, w * 0.5f, h * 0.10f, 220L)
            mainHandler.postDelayed({
                performGlobalAction(GLOBAL_ACTION_HOME)
            }, 420L)
        }, 480L)
        return true
    }

    fun getLiveActiveWindowPackage(): String {
        // Quét cửa sổ TYPE_APPLICATION đang hiển thị thật (tránh bị lớp phủ HUD/SystemUI che hoặc currentForegroundPackage bị cũ)
        runCatching {
            val appWin = windows
                ?.filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
                ?.sortedByDescending { it.layer }
                ?.firstOrNull { w ->
                    val p = w.root?.packageName?.toString()?.trim().orEmpty()
                    p.isNotBlank() && !isIgnoredOverlayOrSystemPackage(p)
                }
            val topPkg = appWin?.root?.packageName?.toString()?.trim().orEmpty()
            if (topPkg.isNotBlank()) return topPkg
        }
        val live = runCatching { rootInActiveWindow?.packageName?.toString()?.trim().orEmpty() }.getOrDefault("")
        if (live.isNotBlank() && !isIgnoredOverlayOrSystemPackage(live)) return live
        return currentForegroundPackage
    }

    fun performHomeAction(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    /**
     * Khởi chạy màn hình chính trực tiếp từ AccessibilityService:
     * Ưu tiên ComponentName đích của Launcher OXPRO (tránh bị Resolver/"android" hoặc đa cửa sổ nuốt lệnh),
     * đồng thời hỗ trợ gọi cả CATEGORY_HOME chuẩn.
     */
    fun launchHomeFromAccessibility(
        explicitHomePkg: String? = null,
        explicitHomeClass: String? = null,
        preferExplicitComponent: Boolean = false
    ): Boolean {
        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED or
            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT

        fun tryExplicitComponent(): Boolean {
            if (explicitHomePkg.isNullOrBlank() || explicitHomePkg == "android" || explicitHomePkg == packageName) return false
            if (!explicitHomeClass.isNullOrBlank()) {
                val compIntent = Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_HOME)
                    component = android.content.ComponentName(explicitHomePkg, explicitHomeClass)
                    addFlags(flags)
                }
                if (runCatching { startActivity(compIntent); true }.getOrDefault(false)) return true
            }
            val exp = packageManager.getLaunchIntentForPackage(explicitHomePkg)?.apply {
                addFlags(flags)
            }
            return exp != null && runCatching { startActivity(exp); true }.getOrDefault(false)
        }

        fun tryCategoryHome(): Boolean {
            val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addFlags(flags)
            }
            return runCatching { startActivity(homeIntent); true }.getOrDefault(false)
        }

        return if (preferExplicitComponent) {
            tryExplicitComponent() || tryCategoryHome()
        } else {
            val okComp = tryExplicitComponent()
            val okCat = tryCategoryHome()
            okComp || okCat
        }
    }

    /**
     * Tìm và bấm trực tiếp nút Home ảo trên thanh điều hướng / thanh trạng thái của đầu OXPRO X360.
     * - Tầng A: Khớp viewId / contentDescription / text (hỗ trợ cả bản ROM FYT/OXPRO tiếng Việt, Anh, Trung).
     * - Tầng B (allowCornerFallback): Nếu nút Home trên SystemUI không có tên/id, chọn đúng icon ngoài cùng góc trên-trái thanh trạng thái.
     */
    private fun tapHomeNodePhysically(node: AccessibilityNodeInfo): Boolean {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        // Ưu tiên chạm cảm ứng thật vào tâm nút Home (tránh KeyButtonView của SystemUI nhận ACTION_CLICK trả về true nhưng bỏ qua!)
        if (rect.width() > 6 && rect.height() > 6) {
            val tapped = dispatchTapAt(rect.centerX().toFloat(), rect.centerY().toFloat())
            if (tapped) return true
        }
        return clickNodeOrParent(node)
    }

    /**
     * Bắn cú chạm cảm ứng vật lý trực tiếp vào tọa độ nút Home OXPRO đã được người dùng chấm 1 lần.
     * Bỏ qua hoàn toàn rào cản BAL của Android và không phụ thuộc viewId/contentDescription của ROM.
     */
    fun tapSavedCustomHomeButton(): Boolean {
        val prefs = com.fadil.obdhud.data.PrefsManager(this)
        if (!prefs.hasCustomHomeButtonCoords()) return false
        return dispatchTapAt(prefs.customHomeButtonX, prefs.customHomeButtonY)
    }

    fun clickSystemHomeButton(allowCornerFallback: Boolean = false): Boolean {
        val dm = resources.displayMetrics
        val maxBarY = (dm.heightPixels * 0.14f).toInt().coerceIn(72, 120)
        val maxLeftX = (dm.widthPixels * 0.16f).toInt().coerceIn(110, 220)
        var cornerCandidate: Pair<Int, AccessibilityNodeInfo>? = null
        val nonHomeTokens = listOf(
            "back", "recent", "overview", "power", "sleep", "screen_off", "vol", "mute",
            "wifi", "bluetooth", "gps", "clock", "time", "quay lại", "đa nhiệm", "tắt màn"
        )

        for (r in getAllWindowRoots()) {
            val pkg = r.packageName?.toString()?.lowercase(Locale.ROOT).orEmpty()
            val isSysBar = pkg.contains("systemui") || pkg.contains("syu") || pkg.contains("fyt") ||
                pkg.contains("oxpro") || pkg.contains("ts.") || pkg.contains("car") ||
                pkg.contains("launcher") || pkg.contains("tw.") || pkg.contains("xyauto") ||
                pkg.contains("microntek") || pkg == "android"
            if (!isSysBar) continue
            val q = ArrayDeque<AccessibilityNodeInfo>()
            q.add(r)
            var visited = 0
            while (q.isNotEmpty() && visited < 240) {
                val n = q.removeFirst()
                visited++
                val vid = n.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
                val desc = n.contentDescription?.toString()?.lowercase(Locale("vi", "VN")).orEmpty()
                val txt = n.text?.toString()?.lowercase(Locale("vi", "VN")).orEmpty()
                val isHomeBtn = (
                    vid.endsWith(":id/home") || vid.contains("nav_home") || vid.contains("btn_home") ||
                        vid.contains("ic_home") || vid.contains("home_btn") || vid.contains("key_home") ||
                        vid.contains("status_home") || vid.contains("iv_home") || vid.contains("top_home") ||
                        vid.contains("left_home") || vid.contains("home_button") || vid.contains("fyt_home") ||
                        desc == "home" || desc == "trang chủ" || desc == "màn hình chính" ||
                        desc.contains("màn hình chính") || desc.contains("trang chủ") ||
                        desc.contains("主页") || desc.contains("首页") ||
                        txt == "home" || txt == "trang chủ"
                    ) && n.isVisibleToUser && n.isEnabled
                if (isHomeBtn && tapHomeNodePhysically(n)) {
                    return true
                }
                val looksNonHome = nonHomeTokens.any { vid.contains(it) || desc.contains(it) || txt.contains(it) }
                if (allowCornerFallback && !looksNonHome && n.isVisibleToUser && n.isEnabled && n.isClickable) {
                    val rect = Rect()
                    n.getBoundsInScreen(rect)
                    val w = rect.width()
                    val h = rect.height()
                    val isTopLeftBar = rect.top in 0..maxBarY && rect.bottom <= maxBarY + 32 &&
                        rect.left in 0..maxLeftX && w in 24..180 && h in 24..120
                    val isLeftDockTop = rect.left in 0..130 && rect.right <= 160 &&
                        rect.top in 0..(dm.heightPixels * 0.22f).toInt().coerceAtLeast(120) &&
                        w in 24..140 && h in 24..140
                    if (isTopLeftBar || isLeftDockTop) {
                        val score = rect.left + rect.top
                        val prev = cornerCandidate
                        if (prev == null || score < prev.first) {
                            cornerCandidate = score to n
                        }
                    }
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
            }
        }
        val fallbackNode = cornerCandidate?.second
        if (allowCornerFallback && fallbackNode != null) {
            return tapHomeNodePhysically(fallbackNode)
        }
        return false
    }

    /**
     * Với app toàn màn hình ẩn thanh trạng thái (YouTube ngang, game, trình phát video):
     * vuốt nhẹ mép trên để hiện thanh OXPRO rồi bấm Home.
     */
    fun revealStatusBarAndPressHome(): Boolean {
        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat().coerceAtLeast(800f)
        val okSwipe = dispatchDrag(w * 0.5f, 4f, w * 0.5f, 96f, 150L)
        mainHandler.postDelayed({
            if (!tapSavedCustomHomeButton()) {
                clickSystemHomeButton(allowCornerFallback = true)
            }
            performGlobalAction(GLOBAL_ACTION_HOME)
        }, 200L)
        return okSwipe
    }
    fun performBackAction(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)
    fun performRecentsAction(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)

    /**
     * Đóng toàn bộ ứng dụng thực sự trên đầu OXPRO X360 (Android 10 FYT):
     * Mở màn hình Đa nhiệm (Recents) -> tự dò nút "Xóa tất cả / Clear all / Đóng tất cả / Thùng rác" -> bấm tự động -> về Home.
     */
    fun clearAllRecentAppsViaRecents(): Boolean {
        val opened = performGlobalAction(GLOBAL_ACTION_RECENTS)
        if (!opened) return false
        val h = android.os.Handler(android.os.Looper.getMainLooper())
        val clickedFlag = java.util.concurrent.atomic.AtomicBoolean(false)
        val dm = resources.displayMetrics
        val screenW = dm.widthPixels.coerceAtLeast(800)
        val screenH = dm.heightPixels.coerceAtLeast(480)
        val idHints = listOf(
            "clear_all", "clearall", "recents_clear", "btn_clear", "delete_all",
            "clean_all", "clear_recents", "dismiss_all", "button_clear", "trash",
            "clean_btn", "kill_all", "clear_memory", "memory_clear", "clean_memory",
            "btn_delete", "delete_btn", "iv_clear", "ic_clear", "rubbish", "recents_clean"
        )
        val textHints = listOf(
            "xóa tất cả", "xoá tất cả", "đóng tất cả", "xóa hết", "xoá hết",
            "đóng hết", "dọn sạch", "clear all", "close all", "dismiss all", "clean all"
        )
        fun tapPoint(x: Float, y: Float): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
            val p = Path().apply { moveTo(x, y) }
            val g = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(p, 0L, 65L))
                .build()
            return runCatching { dispatchGesture(g, null, null) }.getOrDefault(false)
        }
        fun tryFindAndClickClearButton(allowCoordinateTapFallback: Boolean): Boolean {
            if (clickedFlag.get()) return true
            val roots = getAllWindowRoots()
            val q = ArrayDeque<AccessibilityNodeInfo>()
            for (r in roots) q.add(r)
            var visited = 0
            var ramLabelRect: Rect? = null
            var bottomCenterCandidate: AccessibilityNodeInfo? = null
            while (q.isNotEmpty() && visited < 500) {
                val n = q.removeFirst()
                visited++
                if (n.isVisibleToUser && n.isEnabled) {
                    val resId = n.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
                    val txt = n.text?.toString()?.trim()?.lowercase(Locale("vi", "VN")).orEmpty()
                    val desc = n.contentDescription?.toString()?.trim()?.lowercase(Locale("vi", "VN")).orEmpty()
                    val combined = "$txt $desc".trim()
                    val rect = Rect()
                    n.getBoundsInScreen(rect)
                    // Nhận diện dòng chữ RAM ("sẵn có 0,99 GB | 4,0 GB") ở phần dưới màn hình Recents OXPRO
                    if (ramLabelRect == null && rect.centerY() > (screenH * 0.60f) &&
                        (txt.contains(" gb") || txt.contains("sẵn có") || txt.contains("available"))
                    ) {
                        ramLabelRect = Rect(rect)
                    }
                    val isLockOrStorage = resId.contains("lock") || combined.contains("dữ liệu") || combined.contains("bộ nhớ đệm")
                    val idMatch = !isLockOrStorage && resId.isNotBlank() && idHints.any { resId.contains(it) }
                    val txtMatch = !isLockOrStorage && combined.length in 2..28 &&
                        textHints.any { combined.contains(it) }
                    if (idMatch || txtMatch) {
                        if (clickNodeOrTapBounds(n)) {
                            clickedFlag.set(true)
                            h.postDelayed({ runCatching { performGlobalAction(GLOBAL_ACTION_HOME) } }, 750L)
                            return true
                        }
                    }
                    // Tầng 2: Nút icon thùng rác tròn giữa đáy màn hình (OXPRO/FYT không gắn text/contentDesc)
                    val cx = rect.centerX()
                    val cy = rect.centerY()
                    val bw = rect.width()
                    val bh = rect.height()
                    val cls = n.className?.toString()?.lowercase(Locale.ROOT).orEmpty()
                    if (!isLockOrStorage &&
                        cx in (screenW * 0.36f).toInt()..(screenW * 0.64f).toInt() &&
                        cy in (screenH * 0.78f).toInt()..(screenH * 0.98f).toInt() &&
                        bw in 28..240 && bh in 28..240 &&
                        (n.isClickable || cls.contains("image") || cls.contains("button"))
                    ) {
                        bottomCenterCandidate = n
                    }
                }
                for (i in 0 until n.childCount) {
                    n.getChild(i)?.let { q.add(it) }
                }
            }
            val candidate = bottomCenterCandidate
            if (candidate != null && clickNodeOrTapBounds(candidate)) {
                clickedFlag.set(true)
                h.postDelayed({ runCatching { performGlobalAction(GLOBAL_ACTION_HOME) } }, 750L)
                return true
            }
            // Tầng 3: Chạm trực tiếp vào tọa độ nút thùng rác tròn giữa đáy Recents OXPRO X360
            if (allowCoordinateTapFallback) {
                val tapX = screenW * 0.50f
                val tapY = if (ramLabelRect != null) {
                    val belowRam = ramLabelRect.bottom + ((screenH - ramLabelRect.bottom) * 0.52f)
                    belowRam.coerceIn(screenH * 0.84f, screenH * 0.95f)
                } else {
                    screenH * 0.895f
                }
                if (tapPoint(tapX, tapY)) {
                    clickedFlag.set(true)
                    h.postDelayed({ runCatching { performGlobalAction(GLOBAL_ACTION_HOME) } }, 850L)
                    return true
                }
            }
            return false
        }
        h.postDelayed({ runCatching { tryFindAndClickClearButton(false) } }, 500L)
        h.postDelayed({ runCatching { tryFindAndClickClearButton(true) } }, 950L)
        h.postDelayed({
            if (!clickedFlag.get()) {
                runCatching { performGlobalAction(GLOBAL_ACTION_HOME) }
            }
        }, 2_100L)
        return true
    }
    fun performNotificationsAction(): Boolean = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
    fun performQuickSettingsAction(): Boolean = performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
    fun performSplitScreenAction(): Boolean = performGlobalAction(GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN)

    /**
     * Máy trạng thái Trợ năng 4 bước tự động dẫn đường trọn gói trong Vietmap Live:
     * 1) Nếu đã có nút "Bắt đầu / Đi ngay / Dẫn đường" (sau khi nhận intent) -> bấm ngay.
     * 2) Nếu đang ở màn bản đồ chính -> tự bấm kính lúp / thanh tìm kiếm.
     * 3) Tự điền tọa độ (lat, lon) hoặc địa chỉ chuẩn vào ô tìm kiếm.
     * 4) Tự chọn kết quả gợi ý đầu tiên -> tự bấm "Dẫn đường / Đi ngay / Bắt đầu đi".
     */
    private val vietmapAutoNavSeq = java.util.concurrent.atomic.AtomicLong(0L)

    fun autoSearchInVietmapLive(
        queryText: String,
        alreadyHasRoutePreview: Boolean = false,
        onFallbackToGoogleMaps: (() -> Unit)? = null
    ) {
        val target = queryText.trim()
        if (target.isBlank() && onFallbackToGoogleMaps == null) return
        val mySeq = vietmapAutoNavSeq.incrementAndGet()
        val startMs = System.currentTimeMillis()
        val initialWaitMs = 5_500L
        val maxDurationMs = 12_000L
        var sawRouteCard = false
        var clickedDirectionsAtMs = 0L
        var clickedStartAtMs = 0L
        var clickedStartCount = 0
        var triggeredFallback = false

        fun collectAll(node: AccessibilityNodeInfo?, out: MutableList<AccessibilityNodeInfo>) {
            if (node == null) return
            out.add(node)
            for (i in 0 until node.childCount) {
                collectAll(node.getChild(i), out)
            }
        }

        fun nodeLabel(n: AccessibilityNodeInfo): String {
            return (n.text?.toString().orEmpty() + " " + n.contentDescription?.toString().orEmpty())
                .trim()
                .lowercase(java.util.Locale("vi", "VN"))
        }

        fun labelLines(n: AccessibilityNodeInfo): List<String> {
            val raw = n.text?.toString().orEmpty() + "\n" + n.contentDescription?.toString().orEmpty()
            return raw.lineSequence()
                .map { it.trim().lowercase(java.util.Locale("vi", "VN")) }
                .filter { it.isNotEmpty() }
                .toList()
        }

        fun runStep() {
            if (mySeq != vietmapAutoNavSeq.get()) return
            val now = System.currentTimeMillis()
            val elapsed = now - startMs
            if (elapsed > maxDurationMs) {
                if (!sawRouteCard && clickedStartCount == 0 && !triggeredFallback) {
                    triggeredFallback = true
                    onFallbackToGoogleMaps?.invoke()
                }
                return
            }
            var finished = false

            runCatching {
                val roots = getAllWindowRoots()
                val vmRoot = roots.firstOrNull {
                    it.packageName?.toString()?.contains("vietmap", ignoreCase = true) == true
                }
                if (vmRoot == null) {
                    if (onFallbackToGoogleMaps != null && elapsed >= initialWaitMs && !sawRouteCard && !triggeredFallback) {
                        triggeredFallback = true
                        finished = true
                        onFallbackToGoogleMaps.invoke()
                    }
                    return@runCatching
                }

                val allNodes = mutableListOf<AccessibilityNodeInfo>()
                collectAll(vmRoot, allNodes)
                val visibleNodes = allNodes.filter { it.isVisibleToUser }

                // Bước 0: Xử lý hộp thoại "Thay thế lộ trình hiện tại / Đồng ý / Xác nhận"
                val replaceBtn = visibleNodes.firstOrNull { n ->
                    val lines = labelLines(n)
                    lines.any {
                        it == "thay thế" || it == "thay thế lộ trình" || it == "lộ trình mới" ||
                            it == "dẫn đường mới" || it == "đồng ý" || it == "xác nhận" || it == "replace"
                    }
                }
                if (replaceBtn != null && tapNodeBoundsFirst(replaceBtn)) {
                    sawRouteCard = true
                    return@runCatching
                }

                // Bước 1: Nếu Vietmap Live nhận link và hiện nút "Bắt đầu đi / Bắt đầu / Đi ngay" -> bấm ngay!
                val startBtn = visibleNodes.firstOrNull { n ->
                    val lbl = nodeLabel(n)
                    val lines = labelLines(n)
                    val id = n.viewIdResourceName?.lowercase().orEmpty()
                    val isStartText = lines.any { line ->
                        line == "bắt đầu" || line == "bắt đầu đi" || line == "đi ngay" ||
                            line == "bắt đầu dẫn đường" || line.startsWith("bắt đầu đi") ||
                            line.startsWith("bắt đầu dẫn") || line == "start" || line == "go"
                    } || id.contains("btn_start") || id.contains("start_nav") || id.contains("btn_go")
                    isStartText && !lbl.contains("hủy") && !lbl.contains("tìm kiếm") && !lbl.contains("lịch sử")
                }
                if (startBtn != null) {
                    sawRouteCard = true
                    if (clickedStartCount == 0 || now - clickedStartAtMs >= 1_600L) {
                        if (tapNodeBoundsFirst(startBtn)) {
                            clickedStartAtMs = now
                            clickedStartCount++
                            if (clickedStartCount >= 2) finished = true
                            return@runCatching
                        }
                    } else {
                        return@runCatching
                    }
                } else if (clickedStartCount > 0 && now - clickedStartAtMs >= 900L) {
                    // Đã bấm "Bắt đầu đi" và nút biến mất -> đã vào chế độ dẫn đường thành công!
                    finished = true
                    return@runCatching
                }

                // Bước 2: Nút trung gian "Lộ trình / Xem lộ trình / Dẫn đường / Chỉ đường" sau khi nhận link chia sẻ
                if (now - clickedDirectionsAtMs >= 1_800L) {
                    val dirBtn = visibleNodes.firstOrNull { n ->
                        val lbl = nodeLabel(n)
                        val lines = labelLines(n)
                        val id = n.viewIdResourceName?.lowercase().orEmpty()
                        val isDirText = lines.any { line ->
                            line == "lộ trình" || line == "xem lộ trình" || line == "dẫn đường" ||
                                line == "chỉ đường" || line == "đi đến đây" || line == "đi tới đây" ||
                                line == "đến đây" || line == "tìm đường" || line == "navigate" ||
                                line == "directions" || line.startsWith("lộ trình ") || line.startsWith("dẫn đường ")
                        } || id.contains("btn_nav") || id.contains("btn_direction") || id.contains("btn_route")
                        isDirText && !lbl.contains("tìm kiếm") && !lbl.contains("cài đặt") &&
                            !lbl.contains("lịch sử") && !lbl.contains("xem lại lộ trình") && !lbl.contains("hủy lộ trình")
                    }
                    if (dirBtn != null && tapNodeBoundsFirst(dirBtn)) {
                        sawRouteCard = true
                        clickedDirectionsAtMs = now
                        return@runCatching
                    }
                }

                // KHÔNG chạm menu 5 biểu tượng hay kính lúp tìm kiếm trong Vietmap Live nữa!
                // Nếu caller không yêu cầu fallback (onFallbackToGoogleMaps == null, tức đã gửi tọa độ cho Vietmap Live thành công)
                // thì TUYỆT ĐỐI giữ nguyên Vietmap Live, tiếp tục canh bấm nút Lộ trình / Bắt đầu đi đến hết maxDurationMs!
                if (onFallbackToGoogleMaps != null && !sawRouteCard && clickedStartCount == 0 && elapsed >= initialWaitMs && !triggeredFallback) {
                    triggeredFallback = true
                    finished = true
                    onFallbackToGoogleMaps.invoke()
                    return@runCatching
                }
            }

            if (!finished) {
                mainHandler.postDelayed({ runStep() }, 450L)
            }
        }

        mainHandler.postDelayed({ runStep() }, 700L)
    }

    fun performScreenshotAction(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
        } else {
            false
        }
    }

    fun performLockScreenAction(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        } else {
            false
        }
    }

    /**
     * Vuốt / cuộn màn hình OXPRO rảnh tay bằng giọng nói ("Kéo xuống", "Kéo lên", "Vuốt trái", "Vuốt phải").
     */
    fun performSwipeGesture(direction: String): Boolean {
        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat().coerceAtLeast(800f)
        val h = dm.heightPixels.toFloat().coerceAtLeast(480f)
        val path = Path()
        when (direction.uppercase(Locale.ROOT)) {
            "DOWN" -> { // Kéo trang xuống (ngón tay vuốt từ dưới lên)
                path.moveTo(w * 0.5f, h * 0.76f)
                path.lineTo(w * 0.5f, h * 0.24f)
            }
            "UP" -> { // Kéo trang lên (ngón tay vuốt từ trên xuống)
                path.moveTo(w * 0.5f, h * 0.24f)
                path.lineTo(w * 0.5f, h * 0.76f)
            }
            "LEFT" -> {
                path.moveTo(w * 0.78f, h * 0.5f)
                path.lineTo(w * 0.22f, h * 0.5f)
            }
            "RIGHT" -> {
                path.moveTo(w * 0.22f, h * 0.5f)
                path.lineTo(w * 0.78f, h * 0.5f)
            }
            else -> return false
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 260L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return runCatching { dispatchGesture(gesture, null, null) }.getOrDefault(false)
    }

    /**
     * Bấm vào nút/chữ đang hiển thị trên màn hình OXPRO theo giọng nói (VD: "Bỏ qua quảng cáo", "Tiếp tục", "Phát").
     */
    private fun getTopAppWindowRoot(): AccessibilityNodeInfo? {
        runCatching {
            val topApp = windows
                ?.filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
                ?.sortedByDescending { it.layer }
                ?.firstOrNull { w ->
                    val p = w.root?.packageName?.toString()?.trim().orEmpty()
                    p.isNotBlank() && !isIgnoredOverlayOrSystemPackage(p)
                }
            if (topApp?.root != null) return topApp.root
        }
        val active = rootInActiveWindow
        val activePkg = active?.packageName?.toString()?.trim().orEmpty()
        if (active != null && activePkg.isNotBlank() && !isIgnoredOverlayOrSystemPackage(activePkg)) {
            return active
        }
        return getAllWindowRoots().firstOrNull { r ->
            val p = r.packageName?.toString()?.trim().orEmpty()
            p.isNotBlank() && !isIgnoredOverlayOrSystemPackage(p)
        } ?: active
    }

    /**
     * Bấm vào nút/mục hiển thị trên màn hình bằng dữ liệu Trợ năng (text + contentDescription):
     * - Tầng 1: Khớp từ khóa chuẩn (nhanh, chính xác cho "Bỏ qua quảng cáo", "Tiếp tục", "Phát"...).
     * - Tầng 2: So khớp mờ tiếng Việt không dấu theo tỷ lệ từ khớp + ưu tiên node clickable.
     */
    fun clickNodeBySpokenText(spokenQuery: String): Boolean {
        val roots = getAllWindowRoots()
        if (roots.isEmpty()) return false
        val norm = CarAppLauncher.foldVietnamese(spokenQuery)
        if (norm.length < 2) return false
        val keywords = mutableListOf(norm)
        if (norm.contains("bo qua") || norm.contains("quang cao")) {
            keywords.addAll(listOf("bỏ qua quảng cáo", "bỏ qua", "skip ad", "skip ads", "skip"))
        }
        for (root in roots) {
            val target = findNodeByTextKeywords(root, keywords)
            if (target != null && clickNodeOrTapBounds(target)) return true
        }
        // Tầng 2: So khớp mờ theo từ tiếng Việt không dấu (tương tự TalkBack screen-reader)
        val qTokens = norm.split(" ").filter { it.length >= 2 }
        if (qTokens.isEmpty()) return false
        var bestScore = 0
        var bestNode: AccessibilityNodeInfo? = null
        val appRoot = getTopAppWindowRoot() ?: roots.firstOrNull() ?: return false
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(appRoot)
        var visited = 0
        while (q.isNotEmpty() && visited < 320) {
            val n = q.removeFirst()
            visited++
            if (n.isVisibleToUser && n.isEnabled) {
                val rawLabel = listOfNotNull(
                    n.text?.toString()?.trim()?.takeIf { it.isNotBlank() },
                    n.contentDescription?.toString()?.trim()?.takeIf { it.isNotBlank() }
                ).joinToString(" ")
                if (rawLabel.length in 2..120) {
                    val folded = CarAppLauncher.foldVietnamese(rawLabel)
                    var score = when {
                        folded == norm -> 120
                        folded.contains(norm) -> 85
                        else -> {
                            val matched = qTokens.count { t -> folded.contains(t) }
                            if (matched * 100 >= qTokens.size * 65) 45 + matched * 12 else 0
                        }
                    }
                    if (score > 0) {
                        if (n.isClickable || n.parent?.isClickable == true) score += 20
                        if (score > bestScore) {
                            bestScore = score
                            bestNode = n
                        }
                    }
                }
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
        }
        return bestNode != null && clickNodeOrTapBounds(bestNode)
    }

    /**
     * Chọn mục / kết quả theo số thứ tự (1 = đầu tiên, 2 = thứ 2, 3 = thứ 3...) trên màn hình hiện tại
     * (dùng tốt cho kết quả tìm kiếm YouTube, địa điểm Vietmap/Maps, danh sách bài hát, tin nhắn...).
     * Trả về tên mục vừa bấm hoặc null nếu không tìm thấy.
     */
    fun clickVisibleItemByOrdinal(oneBasedIndex: Int): String? {
        if (oneBasedIndex < 1 || oneBasedIndex > 8) return null
        val root = getTopAppWindowRoot() ?: return null
        val dm = resources.displayMetrics
        val minY = (dm.heightPixels * 0.11f).toInt().coerceIn(56, 110)

        data class ClickableItem(val top: Int, val left: Int, val label: String, val node: AccessibilityNodeInfo)
        val candidates = mutableListOf<ClickableItem>()
        val seenLabels = HashSet<String>()

        fun extractCompactLabel(node: AccessibilityNodeInfo): String {
            val parts = LinkedHashSet<String>()
            val q = ArrayDeque<AccessibilityNodeInfo>()
            q.add(node)
            var v = 0
            while (q.isNotEmpty() && v < 40 && parts.size < 2) {
                val cur = q.removeFirst()
                v++
                val t = cur.text?.toString()?.trim().orEmpty()
                val d = cur.contentDescription?.toString()?.trim().orEmpty()
                val pick = when {
                    t.length in 2..70 && !t.all { it.isDigit() || it == ':' || it == '/' || it == '.' } -> t
                    d.length in 2..70 && !d.all { it.isDigit() || it == ':' || it == '/' || it == '.' } -> d
                    else -> ""
                }
                if (pick.isNotBlank()) parts.add(pick)
                for (i in 0 until cur.childCount) cur.getChild(i)?.let { q.add(it) }
            }
            return parts.joinToString(" - ").take(80)
        }

        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var visited = 0
        while (q.isNotEmpty() && visited < 360) {
            val n = q.removeFirst()
            visited++
            if (n.isVisibleToUser && n.isEnabled && n.isClickable && !n.isEditable) {
                val rect = Rect()
                n.getBoundsInScreen(rect)
                if (rect.top >= minY && rect.width() >= 150 && rect.height() >= 48 && rect.height() <= (dm.heightPixels * 0.65f).toInt()) {
                    val label = extractCompactLabel(n)
                    val key = CarAppLauncher.foldVietnamese(label)
                    if (label.length >= 2 && key.isNotBlank() && seenLabels.add(key)) {
                        candidates.add(ClickableItem(rect.top, rect.left, label, n))
                    }
                }
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
        }

        val sorted = candidates.sortedWith(compareBy<ClickableItem> { it.top / 48 }.thenBy { it.left })
        val chosen = sorted.getOrNull(oneBasedIndex - 1) ?: return null
        return if (clickNodeOrTapBounds(chosen.node)) chosen.label else null
    }

    /**
     * Nhập văn bản rảnh tay vào ô nhập liệu (EditText) đang hiện trên màn hình (YouTube, Maps, Zalo, Chrome, Vietmap...).
     * Nếu chưa thấy ô nhập liệu -> tự bấm biểu tượng Tìm kiếm (nếu có) rồi điền chữ sau 360ms.
     */
    fun typeTextIntoVisibleField(textToType: String, autoSubmit: Boolean = true): Boolean {
        val clean = textToType.trim()
        if (clean.isBlank()) return false

        fun findEditable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            var focusedEdit: AccessibilityNodeInfo? = null
            var firstEdit: AccessibilityNodeInfo? = null
            val q = ArrayDeque<AccessibilityNodeInfo>()
            q.add(root)
            var visited = 0
            while (q.isNotEmpty() && visited < 280) {
                val n = q.removeFirst()
                visited++
                if (n.isVisibleToUser && n.isEnabled && n.isEditable) {
                    if (n.isFocused) {
                        focusedEdit = n
                        break
                    }
                    if (firstEdit == null) firstEdit = n
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
            }
            return focusedEdit ?: firstEdit
        }

        fun fillAndSubmit(editNode: AccessibilityNodeInfo): Boolean {
            runCatching { editNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
            runCatching { editNode.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
            val args = android.os.Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, clean)
            }
            val setOk = runCatching { editNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }.getOrDefault(false)
            if (setOk && autoSubmit) {
                mainHandler.postDelayed({
                    var submitted = false
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        submitted = runCatching {
                            editNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                        }.getOrDefault(false)
                    }
                    if (!submitted) {
                        val r2 = getTopAppWindowRoot()
                        val submitBtn = r2?.let {
                            findNodeByTextKeywords(it, listOf("tìm kiếm", "tìm", "search", "gửi", "send", "đi", "go"))
                        }
                        if (submitBtn != null && !submitBtn.isEditable) {
                            clickNodeOrTapBounds(submitBtn)
                        }
                    }
                }, 220L)
            }
            return setOk
        }

        val root = getTopAppWindowRoot() ?: return false
        val edit = findEditable(root)
        if (edit != null) return fillAndSubmit(edit)

        // Chưa mở ô tìm kiếm -> thử bấm nút Search trước rồi điền sau 380ms
        val searchTrigger = findNodeByTextKeywords(root, listOf("tìm kiếm", "search", "tìm"))
        if (searchTrigger != null && clickNodeOrTapBounds(searchTrigger)) {
            mainHandler.postDelayed({
                val r2 = getTopAppWindowRoot() ?: return@postDelayed
                findEditable(r2)?.let { fillAndSubmit(it) }
            }, 380L)
            return true
        }
        return false
    }

    /**
     * Đóng nhanh hộp thoại / quảng cáo / popup đang che màn hình bằng Trợ năng.
     */
    fun dismissBlockingPopup(): Boolean {
        val dismissKeywords = listOf(
            "bỏ qua quảng cáo", "bỏ qua", "để sau", "không phải lúc này",
            "đóng", "hủy", "skip ad", "skip", "dismiss", "close", "not now", "later", "cancel"
        )
        for (root in getAllWindowRoots()) {
            val target = findNodeByTextKeywords(root, dismissKeywords)
            if (target != null && clickNodeOrTapBounds(target)) return true
        }
        return false
    }

    /**
     * Xác nhận / đồng ý hộp thoại hệ thống hoặc xin quyền ("Đồng ý", "Cho phép", "OK", "Trong khi dùng ứng dụng").
     */
    fun confirmActiveDialog(): Boolean {
        for (root in getAllWindowRoots()) {
            val btn1 = root.findAccessibilityNodeInfosByViewId("android:id/button1")?.firstOrNull()
            if (btn1 != null && btn1.isVisibleToUser && btn1.isEnabled && clickNodeOrTapBounds(btn1)) return true
        }
        val confirmKeywords = listOf(
            "trong khi dùng ứng dụng", "chỉ lần này", "cho phép", "đồng ý", "xác nhận",
            "chấp nhận", "tiếp tục", "ok", "while using the app", "allow", "accept", "continue", "agree"
        )
        for (root in getAllWindowRoots()) {
            val target = findNodeByTextKeywords(root, confirmKeywords)
            if (target != null && clickNodeOrTapBounds(target)) return true
        }
        return false
    }

    /**
     * Cuộn thông minh bằng ACTION_SCROLL_FORWARD / BACKWARD trực tiếp trên container cuộn lớn nhất
     * (tránh bấm nhầm vào nội dung khi đang chạy xe); tự lùi về cử chỉ vuốt nếu app không xuất isScrollable.
     */
    fun performSmartScroll(direction: String, repeatCount: Int = 1): Boolean {
        val dir = direction.uppercase(Locale.ROOT)
        val root = getTopAppWindowRoot()
        if (root != null && (dir == "DOWN" || dir == "UP")) {
            var bestScrollable: AccessibilityNodeInfo? = null
            var bestArea = 0
            val q = ArrayDeque<AccessibilityNodeInfo>()
            q.add(root)
            var visited = 0
            while (q.isNotEmpty() && visited < 260) {
                val n = q.removeFirst()
                visited++
                if (n.isVisibleToUser && n.isScrollable) {
                    val r = Rect()
                    n.getBoundsInScreen(r)
                    val area = r.width().coerceAtLeast(0) * r.height().coerceAtLeast(0)
                    if (area > bestArea) {
                        bestArea = area
                        bestScrollable = n
                    }
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
            }
            if (bestScrollable != null) {
                val act = if (dir == "DOWN") AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                var anyOk = false
                repeat(repeatCount.coerceIn(1, 5)) { idx ->
                    if (idx == 0) {
                        if (runCatching { bestScrollable.performAction(act) }.getOrDefault(false)) anyOk = true
                    } else {
                        mainHandler.postDelayed({
                            runCatching { bestScrollable.performAction(act) }
                        }, idx * 240L)
                    }
                }
                if (anyOk) return true
            }
        }
        return performSwipeGesture(dir)
    }

    /**
     * Điều khiển sâu trình phát video (YouTube / ReVanced / SmartTube / FPT Play / Netflix):
     * FULLSCREEN, EXIT_FULLSCREEN, SEEK_FORWARD, SEEK_BACKWARD, CAPTIONS, LIKE.
     */
    fun performVideoPlayerAction(action: String): Boolean {
        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat().coerceAtLeast(800f)
        val h = dm.heightPixels.toFloat().coerceAtLeast(480f)
        when (action.uppercase(Locale.ROOT)) {
            "SEEK_FORWARD" -> {
                val x = w * 0.78f
                val y = h * 0.42f
                dispatchTapAt(x, y)
                mainHandler.postDelayed({ dispatchTapAt(x, y) }, 110L)
                return true
            }
            "SEEK_BACKWARD" -> {
                val x = w * 0.22f
                val y = h * 0.42f
                dispatchTapAt(x, y)
                mainHandler.postDelayed({ dispatchTapAt(x, y) }, 110L)
                return true
            }
            "FULLSCREEN", "EXIT_FULLSCREEN", "CAPTIONS", "LIKE" -> {
                val keywords = when (action.uppercase(Locale.ROOT)) {
                    "FULLSCREEN" -> listOf("toàn màn hình", "phóng to", "enter fullscreen", "full screen", "fullscreen")
                    "EXIT_FULLSCREEN" -> listOf("thoát chế độ toàn màn hình", "thu nhỏ", "exit fullscreen", "minimize", "collapse")
                    "CAPTIONS" -> listOf("phụ đề", "captions", "subtitles", "cc")
                    else -> listOf("thích video này", "thích", "like this video", "like")
                }
                val r1 = getTopAppWindowRoot()
                val direct = r1?.let { findNodeByTextKeywords(it, keywords) }
                if (direct != null && clickNodeOrTapBounds(direct)) return true
                // Chạm nhẹ giữa video để hiện thanh điều khiển rồi bấm sau 280ms
                dispatchTapAt(w * 0.5f, h * 0.42f)
                mainHandler.postDelayed({
                    val r2 = getTopAppWindowRoot() ?: return@postDelayed
                    val btn = findNodeByTextKeywords(r2, keywords)
                    if (btn != null) clickNodeOrTapBounds(btn)
                }, 280L)
                return true
            }
            else -> return false
        }
    }

    /**
     * Điều khiển sâu bản đồ dẫn đường (Vietmap Live / Google Maps / Navitel / GoFa):
     * START_NAV, STOP_NAV, RECENTER, TOGGLE_MUTE.
     */
    fun performNavUiAction(action: String): Boolean {
        val keywords = when (action.uppercase(Locale.ROOT)) {
            "START_NAV" -> listOf("bắt đầu", "đi ngay", "dẫn đường", "khởi hành", "start", "navigate", "go")
            "STOP_NAV" -> listOf("thoát", "hủy dẫn đường", "dừng dẫn đường", "kết thúc", "hủy", "exit", "stop", "cancel")
            "RECENTER" -> listOf("căn giữa", "vị trí của tôi", "tâm bản đồ", "re-center", "recenter", "my location")
            "TOGGLE_MUTE" -> listOf("tắt tiếng", "bật tiếng", "âm thanh", "mute", "unmute", "sound", "alerts only")
            else -> return false
        }
        val root = getTopAppWindowRoot() ?: return false
        val btn = findNodeByTextKeywords(root, keywords)
        return btn != null && clickNodeOrTapBounds(btn)
    }

    /**
     * Trả lời nhanh tin nhắn trong khung chat đang mở (Zalo / Messenger / Telegram / SMS):
     * điền nội dung qua ACTION_SET_TEXT rồi tự bấm nút Gửi.
     */
    fun replyInActiveChat(messageText: String): Boolean {
        val clean = messageText.trim()
        if (clean.isBlank()) return false
        val root = getTopAppWindowRoot() ?: return false

        var editNode: AccessibilityNodeInfo? = null
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var visited = 0
        while (q.isNotEmpty() && visited < 280) {
            val n = q.removeFirst()
            visited++
            if (n.isVisibleToUser && n.isEnabled && n.isEditable) {
                editNode = n
                if (n.isFocused) break
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
        }
        val targetEdit = editNode ?: return false
        runCatching { targetEdit.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
        runCatching { targetEdit.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
        val args = android.os.Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, clean)
        }
        val okSet = runCatching { targetEdit.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }.getOrDefault(false)
        if (!okSet) return false

        mainHandler.postDelayed({
            val r2 = getTopAppWindowRoot() ?: return@postDelayed
            // Tìm nút Gửi theo viewId hoặc text/contentDescription
            var sendNode: AccessibilityNodeInfo? = null
            val q2 = ArrayDeque<AccessibilityNodeInfo>()
            q2.add(r2)
            var v2 = 0
            while (q2.isNotEmpty() && v2 < 280) {
                val n = q2.removeFirst()
                v2++
                if (n.isVisibleToUser && n.isEnabled && !n.isEditable) {
                    val vid = n.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
                    val lbl = listOfNotNull(
                        n.text?.toString()?.trim(),
                        n.contentDescription?.toString()?.trim()
                    ).joinToString(" ").lowercase(Locale("vi", "VN"))
                    if (vid.contains("send") || lbl == "gửi" || lbl == "send" || lbl.contains("gửi tin")) {
                        sendNode = n
                        break
                    }
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { q2.add(it) }
            }
            if (sendNode != null) {
                clickNodeOrTapBounds(sendNode)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching { targetEdit.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) }
            }
        }, 260L)
        return true
    }

    /**
     * Liệt kê tối đa [maxItems] nút/mục có thể bấm trên màn hình hiện tại để người lái biết cần nói gì.
     */
    fun listClickableActionsOnScreen(maxItems: Int = 8): List<String> {
        val root = getTopAppWindowRoot() ?: return emptyList()
        val out = LinkedHashSet<String>()
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var visited = 0
        while (q.isNotEmpty() && visited < 320 && out.size < maxItems) {
            val n = q.removeFirst()
            visited++
            if (n.isVisibleToUser && n.isEnabled && (n.isClickable || n.parent?.isClickable == true)) {
                val txt = n.text?.toString()?.trim().orEmpty()
                val desc = n.contentDescription?.toString()?.trim().orEmpty()
                val pick = when {
                    txt.length in 2..40 && !txt.all { it.isDigit() || it == ':' || it == '/' } -> txt
                    desc.length in 2..40 && !desc.all { it.isDigit() || it == ':' || it == '/' } -> desc
                    else -> ""
                }
                if (pick.isNotBlank()) out.add(pick)
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
        }
        return out.toList()
    }

    /**
     * Phóng to / thu nhỏ bằng cử chỉ 2 ngón (pinch-to-zoom) trên bản đồ (Vietmap, Google Maps), ảnh hoặc trình duyệt.
     */
    fun performPinchZoom(zoomIn: Boolean): Boolean {
        val dm = resources.displayMetrics
        val cx = dm.widthPixels.toFloat().coerceAtLeast(800f) * 0.5f
        val cy = dm.heightPixels.toFloat().coerceAtLeast(480f) * 0.5f
        val near = (dm.heightPixels * 0.08f).coerceIn(45f, 90f)
        val far = (dm.heightPixels * 0.26f).coerceIn(150f, 260f)
        val p1 = Path().apply {
            if (zoomIn) { moveTo(cx - near, cy); lineTo(cx - far, cy) }
            else { moveTo(cx - far, cy); lineTo(cx - near, cy) }
        }
        val p2 = Path().apply {
            if (zoomIn) { moveTo(cx + near, cy); lineTo(cx + far, cy) }
            else { moveTo(cx + far, cy); lineTo(cx + near, cy) }
        }
        val s1 = GestureDescription.StrokeDescription(p1, 0L, 280L)
        val s2 = GestureDescription.StrokeDescription(p2, 0L, 280L)
        val gesture = GestureDescription.Builder().addStroke(s1).addStroke(s2).build()
        return runCatching { dispatchGesture(gesture, null, null) }.getOrDefault(false)
    }

    /**
     * Trả lời / từ chối / kết thúc cuộc gọi hoặc bật loa ngoài rảnh tay (Bluetooth đầu OXPRO, Zalo, Messenger).
     */
    fun handleCallAction(action: String): Boolean {
        val (idKeys, textKeys) = when (action.uppercase(Locale.ROOT)) {
            "ANSWER" -> listOf("answer", "accept", "pickup", "btn_ok", "call_in") to
                listOf("trả lời", "nghe máy", "nhận cuộc gọi", "chấp nhận", "answer", "accept", "pick up")
            "END" -> listOf("end", "decline", "reject", "hangup", "hang_up", "disconnect") to
                listOf("từ chối", "kết thúc", "cúp máy", "ngắt cuộc gọi", "decline", "reject", "end call", "hang up")
            "SPEAKER" -> listOf("speaker", "audio", "handsfree") to
                listOf("loa ngoài", "loa", "speaker")
            else -> return false
        }
        for (root in getAllWindowRoots()) {
            val q = ArrayDeque<AccessibilityNodeInfo>()
            q.add(root)
            var visited = 0
            while (q.isNotEmpty() && visited < 220) {
                val n = q.removeFirst()
                visited++
                if (n.isVisibleToUser && n.isEnabled) {
                    val vid = n.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
                    if (idKeys.any { vid.contains(it) } && clickNodeOrTapBounds(n)) return true
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
            }
            val byText = findNodeByTextKeywords(root, textKeys)
            if (byText != null && clickNodeOrTapBounds(byText)) return true
        }
        return false
    }

    /**
     * Chạm nhanh theo vùng màn hình (TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT, CENTER) cho nút không có nhãn chữ.
     */
    fun clickByScreenRegion(region: String): Boolean {
        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat().coerceAtLeast(800f)
        val h = dm.heightPixels.toFloat().coerceAtLeast(480f)
        val (tx, ty) = when (region.uppercase(Locale.ROOT)) {
            "TOP_LEFT" -> w * 0.12f to h * 0.16f
            "TOP_RIGHT" -> w * 0.88f to h * 0.16f
            "BOTTOM_LEFT" -> w * 0.12f to h * 0.86f
            "BOTTOM_RIGHT" -> w * 0.88f to h * 0.86f
            "CENTER" -> w * 0.50f to h * 0.50f
            else -> return false
        }
        return dispatchTapAt(tx, ty)
    }

    /**
     * Nhấn giữ (long-press) vào nút / mục theo tên nói ("giữ nút ...", "nhấn giữ ...").
     */
    fun longClickNodeBySpokenText(spokenQuery: String): Boolean {
        val norm = CarAppLauncher.foldVietnamese(spokenQuery)
        if (norm.length < 2) return false
        val root = getTopAppWindowRoot() ?: return false
        val target = findNodeByTextKeywords(root, listOf(norm)) ?: return false
        if (runCatching { target.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK) }.getOrDefault(false)) {
            return true
        }
        val rect = Rect()
        target.getBoundsInScreen(rect)
        if (rect.width() <= 4 || rect.height() <= 4) return false
        val p = Path().apply { moveTo(rect.centerX().toFloat(), rect.centerY().toFloat()) }
        val stroke = GestureDescription.StrokeDescription(p, 0L, 650L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return runCatching { dispatchGesture(gesture, null, null) }.getOrDefault(false)
    }

    /**
     * Xóa sạch nội dung ô nhập liệu (EditText) đang hiển thị.
     */
    fun clearFocusedTextField(): Boolean {
        val root = getTopAppWindowRoot() ?: return false
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var visited = 0
        while (q.isNotEmpty() && visited < 260) {
            val n = q.removeFirst()
            visited++
            if (n.isVisibleToUser && n.isEnabled && n.isEditable) {
                val args = android.os.Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
                }
                if (runCatching { n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }.getOrDefault(false)) {
                    return true
                }
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
        }
        return false
    }

    /**
     * Quay lại nhiều bước liên tiếp (2..4 nhịp Back) để thoát sâu khỏi các trang con.
     */
    fun performMultiBack(steps: Int): Boolean {
        val count = steps.coerceIn(1, 4)
        var ok = performGlobalAction(GLOBAL_ACTION_BACK)
        for (i in 1 until count) {
            mainHandler.postDelayed({ performGlobalAction(GLOBAL_ACTION_BACK) }, i * 240L)
        }
        return ok
    }

    /**
     * Đọc nhanh thông tin dẫn đường đang hiện trên bản đồ (ETA, quãng đường còn lại, hướng rẽ, giới hạn tốc độ).
     */
    fun readActiveNavigationStatus(): String {
        val root = getTopAppWindowRoot() ?: return ""
        val navCues = listOf("phút", "giờ", "km", "m ", "rẽ trái", "rẽ phải", "đi thẳng", "vòng xuyến", "lối ra", "tới nơi", "giới hạn", "camera", "min", "hr")
        val found = LinkedHashSet<String>()
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var visited = 0
        while (q.isNotEmpty() && visited < 320 && found.size < 6) {
            val n = q.removeFirst()
            visited++
            if (n.isVisibleToUser) {
                val raw = listOfNotNull(
                    n.text?.toString()?.trim()?.takeIf { it.length in 2..65 },
                    n.contentDescription?.toString()?.trim()?.takeIf { it.length in 2..65 }
                ).firstOrNull().orEmpty()
                if (raw.isNotBlank()) {
                    val low = raw.lowercase(Locale("vi", "VN"))
                    if (navCues.any { low.contains(it) }) {
                        found.add(raw)
                    }
                }
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
        }
        return found.joinToString(", ")
    }

    /**
     * Gạt công tắc (Switch / CheckBox) theo tên mục đang hiện trên màn hình Cài đặt hoặc ứng dụng.
     * Trả về trạng thái mới ("đã bật" / "đã tắt") hoặc null nếu không tìm thấy.
     */
    fun toggleSwitchBySpokenText(spokenQuery: String): String? {
        val norm = CarAppLauncher.foldVietnamese(spokenQuery)
        if (norm.length < 2) return null
        val root = getTopAppWindowRoot() ?: return null
        val labelNode = findNodeByTextKeywords(root, listOf(norm)) ?: return null
        // Tìm Switch/CheckBox trong cùng dòng (parent hoặc grandparent)
        var ancestor: AccessibilityNodeInfo? = labelNode.parent
        var hops = 0
        while (ancestor != null && hops < 3) {
            val q = ArrayDeque<AccessibilityNodeInfo>()
            q.add(ancestor)
            var v = 0
            while (q.isNotEmpty() && v < 40) {
                val cur = q.removeFirst()
                v++
                if (cur.isCheckable && cur.isVisibleToUser && cur.isEnabled) {
                    val wasChecked = cur.isChecked
                    if (clickNodeOrTapBounds(cur)) {
                        return if (!wasChecked) "đã bật" else "đã tắt"
                    }
                }
                for (i in 0 until cur.childCount) cur.getChild(i)?.let { q.add(it) }
            }
            ancestor = ancestor.parent
            hops++
        }
        return if (clickNodeOrTapBounds(labelNode)) "đã chuyển trạng thái" else null
    }

    /**
     * Tự động phát hiện và đóng hộp thoại hệ thống báo ứng dụng treo (ANR: "không phản hồi" / "isn't responding")
     * để không che mất bản đồ hoặc camera khi đang lái xe.
     */
    private fun tryAutoDismissAnrDialog(): Boolean {
        val root = rootInActiveWindow ?: return false
        val texts = LinkedHashSet<String>()
        collectReadableTexts(root, texts, 10)
        val joined = CarAppLauncher.foldVietnamese(texts.joinToString(" "))
        val isAnr = joined.contains("khong phan hoi") ||
            joined.contains("isn't responding") ||
            joined.contains("isnt responding") ||
            joined.contains("not responding") ||
            joined.contains("da dung") ||
            joined.contains("keeps stopping")
        if (!isAnr) return false
        val closeBtn = findNodeByTextKeywords(
            root,
            listOf("dong ung dung", "close app", "ok", "dong", "close")
        )
        return if (closeBtn != null) clickNodeOrTapBounds(closeBtn) else false
    }

    /**
     * Tìm kiếm toàn bộ dòng chữ / nhãn hiển thị trên màn hình khớp với [query] (không dấu, gần đúng).
     */
    fun findAndReadMatchingLines(query: String, maxMatches: Int = 5): List<String> {
        val normQuery = CarAppLauncher.foldVietnamese(query)
        if (normQuery.length < 2) return emptyList()
        val root = getTopAppWindowRoot() ?: return emptyList()
        val allItems = LinkedHashSet<String>()
        collectReadableTexts(root, allItems, 80)
        val tokens = normQuery.split(" ").filter { it.length >= 2 }
        val matches = ArrayList<String>()
        for (line in allItems) {
            val folded = CarAppLauncher.foldVietnamese(line)
            if (folded.contains(normQuery) || (tokens.size >= 2 && tokens.all { folded.contains(it) })) {
                matches.add(line)
                if (matches.size >= maxMatches) break
            }
        }
        return matches
    }

    /**
     * Sao chép nội dung chữ chính đang hiển thị trên màn hình vào Bộ nhớ tạm (Clipboard).
     */
    fun copyVisibleSummaryToClipboard(): String? {
        val summary = readVisibleScreenSummary(10).trim()
        if (summary.isBlank()) return null
        return runCatching {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
            cm.setPrimaryClip(ClipData.newPlainText("FadilHUD", summary))
            summary
        }.getOrNull()
    }

    /**
     * Dán nội dung từ Bộ nhớ tạm (Clipboard) vào ô nhập liệu đang hiện trên màn hình.
     */
    fun pasteClipboardIntoVisibleField(): Boolean {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        val clipText = cm.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
        if (clipText.isBlank()) return false
        val root = getTopAppWindowRoot() ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable && focused.isVisibleToUser) {
            if (focused.performAction(AccessibilityNodeInfo.ACTION_PASTE)) return true
        }
        return typeTextIntoVisibleField(clipText)
    }

    /**
     * Điều chỉnh thanh trượt (SeekBar / Slider) đang hiển thị trên màn hình theo [stepPercent] (+ hoặc - %).
     */
    fun adjustVisibleSlider(stepPercent: Int): String? {
        val root = getTopAppWindowRoot() ?: return null
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var visited = 0
        while (q.isNotEmpty() && visited < 220) {
            val cur = q.removeFirst()
            visited++
            val cls = cur.className?.toString()?.lowercase(Locale.ROOT).orEmpty()
            val isSlider = cls.contains("seekbar") || cls.contains("slider") || cur.rangeInfo != null
            if (isSlider && cur.isVisibleToUser && cur.isEnabled) {
                val ri = cur.rangeInfo
                if (ri != null && ri.max > ri.min) {
                    val span = ri.max - ri.min
                    val nextVal = (ri.current + span * (stepPercent / 100f)).coerceIn(ri.min, ri.max)
                    val args = Bundle().apply {
                        putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, nextVal)
                    }
                    if (cur.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, args)) {
                        val pct = (((nextVal - ri.min) / span) * 100f).toInt().coerceIn(0, 100)
                        return "$pct%"
                    }
                }
                val scrollAct = if (stepPercent >= 0) {
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                } else {
                    AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                }
                if (cur.performAction(scrollAct)) {
                    return if (stepPercent >= 0) "đã tăng" else "đã giảm"
                }
            }
            for (i in 0 until cur.childCount) cur.getChild(i)?.let { q.add(it) }
        }
        return null
    }

    /**
     * Các thao tác mở rộng cho trình phát nhạc/video hoặc trang web/ứng dụng:
     * SHUFFLE (phát ngẫu nhiên), REPEAT (lặp lại bài), REFRESH (tải lại/làm mới).
     */
    fun performMediaOrPageExtraAction(actionType: String): Boolean {
        val root = getTopAppWindowRoot() ?: return false
        val keywords = when (actionType) {
            "SHUFFLE" -> listOf("ngau nhien", "tron bai", "shuffle")
            "REPEAT" -> listOf("lap lai", "phat lai", "repeat", "loop")
            "REFRESH" -> listOf("tai lai", "lam moi", "cap nhat lai", "refresh", "reload")
            else -> return false
        }
        val node = findNodeByTextKeywords(root, keywords)
        if (node != null && clickNodeOrTapBounds(node)) return true
        if (actionType == "REFRESH") {
            return performSmartScroll("UP")
        }
        return false
    }

    /**
     * Đọc nội dung hộp thoại / cảnh báo (AlertDialog / Popup) đang nổi trên màn hình.
     */
    fun readActiveDialogDetails(): String {
        val root = rootInActiveWindow ?: getTopAppWindowRoot() ?: return ""
        val items = LinkedHashSet<String>()
        collectReadableTexts(root, items, 10)
        if (items.isEmpty()) return ""
        return items.take(6).joinToString(". ")
    }

    /**
     * Đọc nhanh tối đa [maxItems] dòng chữ / nhãn Trợ năng chính đang hiển thị trên ứng dụng tiền cảnh (tương tự TalkBack).
     */
    fun readVisibleScreenSummary(maxItems: Int = 8): String {
        val root = getTopAppWindowRoot() ?: return ""
        val pkg = root.packageName?.toString()?.trim().orEmpty()
        val appLabel = if (pkg.isNotBlank()) CarAppLauncher.getAppLabel(this, pkg) else ""
        val items = LinkedHashSet<String>()
        collectReadableTexts(root, items, maxItems)
        if (items.isEmpty()) return if (appLabel.isNotBlank()) "Đang mở $appLabel nhưng màn hình không có chữ đọc được" else ""
        val body = items.joinToString(", ")
        return if (appLabel.isNotBlank()) "Đang mở $appLabel: $body" else body
    }

    private fun collectReadableTexts(
        node: AccessibilityNodeInfo?,
        out: LinkedHashSet<String>,
        maxItems: Int,
        depth: Int = 0,
        visited: IntArray = intArrayOf(0)
    ) {
        if (node == null || out.size >= maxItems || depth > 24 || visited[0] >= 300) return
        visited[0]++
        if (node.isVisibleToUser) {
            val txt = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val pick = when {
                txt.length in 2..64 && !txt.all { it.isDigit() || it == ':' || it == '/' || it == '.' || it == '-' } -> txt
                desc.length in 2..64 && !desc.all { it.isDigit() || it == ':' || it == '/' || it == '.' || it == '-' } -> desc
                else -> ""
            }
            if (pick.isNotBlank()) {
                out.add(pick)
            }
        }
        if (out.size >= maxItems) return
        for (i in 0 until node.childCount) {
            collectReadableTexts(node.getChild(i), out, maxItems, depth + 1, visited)
            if (out.size >= maxItems || visited[0] >= 300) break
        }
    }

    private fun findNodeByTextKeywords(
        node: AccessibilityNodeInfo?,
        keywords: List<String>
    ): AccessibilityNodeInfo? {
        if (node == null) return null
        val foldedKeywords = keywords.map { CarAppLauncher.foldVietnamese(it) }.filter { it.isNotBlank() }
        if (foldedKeywords.isEmpty()) return null
        return findNodeByFoldedKeywords(node, foldedKeywords, 0, intArrayOf(0))
    }

    private fun findNodeByFoldedKeywords(
        node: AccessibilityNodeInfo?,
        foldedKeywords: List<String>,
        depth: Int,
        visited: IntArray
    ): AccessibilityNodeInfo? {
        if (node == null || depth > 24 || visited[0] >= 260) return null
        visited[0]++
        val textNorm = CarAppLauncher.foldVietnamese(node.text?.toString().orEmpty())
        val descNorm = CarAppLauncher.foldVietnamese(node.contentDescription?.toString().orEmpty())
        for (kwNorm in foldedKeywords) {
            if (textNorm == kwNorm || descNorm == kwNorm ||
                (kwNorm.length >= 4 && (textNorm.contains(kwNorm) || descNorm.contains(kwNorm)))
            ) {
                return node
            }
        }
        for (i in 0 until node.childCount) {
            val found = findNodeByFoldedKeywords(node.getChild(i), foldedKeywords, depth + 1, visited)
            if (found != null) return found
            if (visited[0] >= 260) break
        }
        return null
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 5) {
            if (cur.isClickable && cur.isEnabled) {
                if (cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            }
            cur = cur.parent
            depth++
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    /**
     * Kéo/chạm trực tiếp lên thanh trượt độ sáng (SeekBar) trong bảng thông báo nhanh của đầu OXPRO X360
     * để MCU phần cứng thực sự thay đổi độ sáng nền (vượt qua giới hạn Settings.System trên Topway/FYT).
     */
    private fun isQuickSettingsShadeVisible(): Boolean {
        val curPkg = rootInActiveWindow?.packageName?.toString().orEmpty()
        if (curPkg.equals("com.android.systemui", ignoreCase = true)) return true
        if (findSeekBarNode() != null) return true
        val qsKeywords = listOf("tắt màn hình", "dọn bộ nhớ", "bảo vệ mắt", "chế độ ngủ", "khởi động lại")
        for (r in getAllWindowRoots()) {
            if (findNodeByTextKeywords(r, qsKeywords) != null) return true
        }
        return false
    }

    private fun swipeUpCloseShade() {
        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat().coerceAtLeast(800f)
        val h = dm.heightPixels.toFloat().coerceAtLeast(480f)
        // Vuốt từ giữa-dưới thanh điều khiển nhanh lên sát mép trên (không bấm Back nhầm vào Vietmap)
        dispatchDrag(w * 0.5f, h * 0.52f, w * 0.5f, 4f, 190L)
    }

    private fun dismissNotificationShadeSafely(attempt: Int = 0) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
        } else {
            @Suppress("DEPRECATION")
            runCatching { sendBroadcast(Intent(Intent.ACTION_CLOSE_SYSTEM_DIALOGS)) }
        }
        // Đóng nốt hàng nút ngang OXPRO (Bảo vệ mắt / Tắt màn hình / Dọn bộ nhớ) nếu vẫn còn treo lơ lửng phía trên
        if (isQuickSettingsShadeVisible()) {
            val curPkg = rootInActiveWindow?.packageName?.toString().orEmpty()
            if (curPkg.equals("com.android.systemui", ignoreCase = true)) {
                performGlobalAction(GLOBAL_ACTION_BACK)
            }
            swipeUpCloseShade()
        }
        if (attempt < 1) {
            mainHandler.postDelayed({
                if (isQuickSettingsShadeVisible()) {
                    dismissNotificationShadeSafely(attempt = attempt + 1)
                }
            }, 380L)
        }
    }

    private fun swipeDownQuickSettingsShade(): Boolean {
        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat().coerceAtLeast(800f)
        val h = dm.heightPixels.toFloat().coerceAtLeast(480f)
        return dispatchDrag(w * 0.5f, 4f, w * 0.5f, h * 0.55f, 260L)
    }

    private fun openQuickSettingsPanel(): Boolean {
        if (performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)) return true
        if (performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)) return true
        return swipeDownQuickSettingsShade()
    }

    private fun setSeekNodeProgressAndTap(
        seekNode: AccessibilityNodeInfo,
        ratio01: Float,
        currentRatio01: Float? = null
    ): Boolean {
        val clampedRatio = ratio01.coerceIn(0.01f, 0.99f)
        // 1. Thử ACTION_SET_PROGRESS chuẩn Android nếu SeekBar hỗ trợ RangeInfo
        runCatching {
            val ri = seekNode.rangeInfo
            if (ri != null && ri.max > ri.min) {
                val targetVal = ri.min + (ri.max - ri.min) * clampedRatio
                val args = Bundle().apply {
                    putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, targetVal)
                }
                seekNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, args)
            }
        }
        // 2. Kéo dứt khoát từ vị trí nút trượt hiện tại -> vị trí đích (vượt ngưỡng touchSlop trên ROM OXPRO/FYT)
        val rect = Rect()
        seekNode.getBoundsInScreen(rect)
        val isVertical = rect.height() > rect.width()
        if (isVertical) {
            if (rect.height() <= 40 || rect.width() <= 6) return false
            val pad = (rect.height() * 0.05f)
            val usableH = (rect.height() - pad * 2f).coerceAtLeast(10f)
            val targetY = (rect.bottom - pad - usableH * clampedRatio).coerceIn(rect.top + 6f, rect.bottom - 6f)
            val targetX = rect.centerX().toFloat()
            val startY = if (currentRatio01 != null) {
                (rect.bottom - pad - usableH * currentRatio01.coerceIn(0.01f, 0.99f)).coerceIn(rect.top + 6f, rect.bottom - 6f)
            } else {
                (targetY + 48f).coerceIn(rect.top + 6f, rect.bottom - 6f)
            }
            if (kotlin.math.abs(targetY - startY) >= 10f) {
                dispatchDrag(targetX, startY, targetX, targetY, 220L)
            } else {
                dispatchTapAt(targetX, targetY)
            }
            return true
        }
        if (rect.width() <= 40 || rect.height() <= 6) return false
        val pad = (rect.width() * 0.04f)
        val usableW = (rect.width() - pad * 2f).coerceAtLeast(10f)
        val targetX = (rect.left + pad + usableW * clampedRatio).coerceIn(rect.left + 6f, rect.right - 6f)
        val targetY = rect.centerY().toFloat()
        val startX = if (currentRatio01 != null) {
            (rect.left + pad + usableW * currentRatio01.coerceIn(0.01f, 0.99f)).coerceIn(rect.left + 6f, rect.right - 6f)
        } else {
            (targetX - 48f).coerceIn(rect.left + 6f, rect.right - 6f)
        }
        if (kotlin.math.abs(targetX - startX) >= 10f) {
            dispatchDrag(startX, targetY, targetX, targetY, 220L)
        } else {
            dispatchTapAt(targetX, targetY)
        }
        return true
    }

    private fun tapBrightnessSeekBar(clamped: Int): Boolean {
        val seekNode = findSeekBarNode()
        if (seekNode != null && setSeekNodeProgressAndTap(seekNode, clamped / 100f)) {
            lastAppliedBrightnessPct = clamped
            return true
        }
        // Dự phòng cho ROM OXPRO vẽ thanh độ sáng bằng View tùy chỉnh ngay dưới hàng nút ("Tắt màn hình" / "Dọn bộ nhớ" / "Bảo vệ mắt")
        val roots = getAllWindowRoots()
        val tileLabels = listOf("tắt màn hình", "dọn bộ nhớ", "bảo vệ mắt", "chế độ ngủ")
        for (r in roots) {
            val tile = findNodeByTextKeywords(r, tileLabels)
            if (tile != null) {
                val tRect = Rect()
                tile.getBoundsInScreen(tRect)
                val dm = resources.displayMetrics
                val w = dm.widthPixels.toFloat().coerceAtLeast(800f)
                val h = dm.heightPixels.toFloat().coerceAtLeast(480f)
                if (tRect.bottom in 80..(h * 0.75f).toInt()) {
                    val sliderLeft = w * 0.10f
                    val sliderRight = w * 0.84f
                    val targetX = sliderLeft + (sliderRight - sliderLeft) * (clamped / 100f)
                    val targetY = (tRect.bottom + 52f).coerceAtMost(h - 24f)
                    val startX = (targetX - 18f).coerceAtLeast(sliderLeft)
                    dispatchDrag(startX, targetY, targetX, targetY, 130L)
                    lastAppliedBrightnessPct = clamped
                    return true
                }
            }
        }
        return false
    }

    fun setQuickSettingsBrightnessPercent(percent: Int): Boolean {
        val clamped = percent.coerceIn(5, 100)
        val opened = openQuickSettingsPanel()
        if (!opened) return false

        mainHandler.postDelayed({
            if (tapBrightnessSeekBar(clamped)) {
                mainHandler.postDelayed({ dismissNotificationShadeSafely() }, 450L)
            } else {
                // ROM OXPRO đôi khi trả true ảo cho GLOBAL_ACTION_QUICK_SETTINGS -> vuốt tay trực tiếp từ mép trên xuống rồi kéo độ sáng!
                swipeDownQuickSettingsShade()
                mainHandler.postDelayed({
                    tapBrightnessSeekBar(clamped)
                    mainHandler.postDelayed({ dismissNotificationShadeSafely() }, 450L)
                }, 480L)
            }
        }, 520L)
        return true
    }

    /**
     * Đọc mức âm lượng MCU thực tế đang hiển thị trên thanh trạng thái đầu OXPRO X360 (VD: 🔊 12).
     */
    fun readStatusBarVolume(): Int? {
        val node = findStatusBarVolumeNode() ?: return lastKnownMcuVolume
        val txt = node.text?.toString()?.trim().orEmpty()
        val v = txt.toIntOrNull()
        if (v != null && v in 0..40) {
            lastKnownMcuVolume = v
            return v
        }
        return lastKnownMcuVolume
    }

    private fun findStatusBarVolumeNode(): AccessibilityNodeInfo? {
        val dm = resources.displayMetrics
        val w = dm.widthPixels.coerceAtLeast(800)
        val roots = getAllWindowRoots()
        // Ưu tiên node có viewId chứa "vol" hoặc "sound" trên thanh trạng thái
        for (r in roots) {
            val q = ArrayDeque<AccessibilityNodeInfo>()
            q.add(r)
            var visited = 0
            while (q.isNotEmpty() && visited < 180) {
                val n = q.removeFirst()
                visited++
                val vid = n.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
                val desc = n.contentDescription?.toString()?.lowercase(Locale("vi", "VN")).orEmpty()
                val rect = Rect()
                n.getBoundsInScreen(rect)
                val inTopOrSideBar = (rect.top in 0..135 && rect.bottom in 10..165) ||
                    (rect.left in 0..145 && rect.right in 10..180)
                if (inTopOrSideBar) {
                    if (vid.contains("vol") || vid.contains("sound") || vid.contains("audio") ||
                        desc.contains("âm lượng") || desc.contains("volume") || desc.contains("loa")) {
                        return n
                    }
                }
                for (i in 0 until n.childCount) {
                    n.getChild(i)?.let { q.add(it) }
                }
            }
        }
        return null
    }

    /**
     * Chỉnh âm lượng loa phần cứng MCU trên đầu OXPRO X360 bằng cách chạm biểu tượng loa trên thanh trạng thái
     * rồi kéo thanh trượt âm lượng gốc (hoặc bấm nút +/-) khi Android khóa STREAM_MUSIC.
     */
    private fun readNumericVolumeNearSeek(seek: AccessibilityNodeInfo): Int? {
        var container: AccessibilityNodeInfo? = seek.parent
        var depth = 0
        while (container != null && depth < 3) {
            val q = ArrayDeque<AccessibilityNodeInfo>()
            q.add(container)
            var visited = 0
            while (q.isNotEmpty() && visited < 40) {
                val n = q.removeFirst()
                visited++
                val txt = n.text?.toString()?.trim().orEmpty()
                val num = txt.toIntOrNull()
                if (num != null && num in 0..40 && txt.length <= 2) {
                    return num
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
            }
            container = container.parent
            depth++
        }
        return null
    }

    fun setMcuVolumeViaStatusBar(
        targetLevel: Int?,
        isRaise: Boolean,
        steps: Int,
        targetPercent: Int? = null
    ): Boolean {
        val volNode = findStatusBarVolumeNode()
        val openedPopup = if (volNode != null) {
            clickNodeOrTapBounds(volNode)
        } else {
            // Bật popup thanh kéo âm lượng gốc của màn OXPRO X360
            runCatching {
                val am = getSystemService(android.content.Context.AUDIO_SERVICE) as? android.media.AudioManager
                am?.adjustVolume(android.media.AudioManager.ADJUST_SAME, android.media.AudioManager.FLAG_SHOW_UI)
                am != null
            }.getOrDefault(false)
        }
        if (!openedPopup) return false

        fun tryTapVolumeStepButton(): Boolean {
            val keys = if (isRaise) listOf("vol_up", "volume_up", "vol_add", "volume_plus", "add", "plus", "+")
            else listOf("vol_down", "volume_down", "vol_sub", "volume_minus", "sub", "minus", "-")
            for (r in getAllWindowRoots()) {
                val pkg = r.packageName?.toString()?.lowercase(Locale.ROOT).orEmpty()
                if (!pkg.contains("systemui") && !pkg.contains("syu") && !pkg.contains("fyt") && !pkg.contains("ts.") && !pkg.contains("car")) continue
                val q = ArrayDeque<AccessibilityNodeInfo>()
                q.add(r)
                var v = 0
                while (q.isNotEmpty() && v < 120) {
                    val n = q.removeFirst()
                    v++
                    val vid = n.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
                    val txt = n.text?.toString()?.trim().orEmpty()
                    val match = keys.any { k -> (k.length > 1 && vid.contains(k)) || txt == k }
                    if (match && n.isVisibleToUser) {
                        val taps = steps.coerceIn(1, 6)
                        repeat(taps) { idx ->
                            mainHandler.postDelayed({ clickNodeOrTapBounds(n) }, idx * 90L)
                        }
                        return true
                    }
                    for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
                }
            }
            return false
        }

        fun applySeekOnce(): Boolean {
            val seek = findVolumeSeekBarNode()
            if (seek != null) {
                val ri = seek.rangeInfo
                val hasRange = ri != null && ri.max > ri.min
                val realMax = if (hasRange) ri!!.max.toInt().coerceIn(5, 100) else lastKnownMcuMax
                val realMin = if (hasRange) ri!!.min.toInt().coerceAtLeast(0) else 0
                val textNum = readNumericVolumeNearSeek(seek)
                val realCur = when {
                    hasRange -> ri!!.current.toInt().coerceIn(realMin, realMax)
                    textNum != null -> textNum.coerceIn(realMin, realMax)
                    else -> (readStatusBarVolume() ?: lastKnownMcuVolume ?: (realMax / 2)).coerceIn(realMin, realMax)
                }
                val span = (realMax - realMin).coerceAtLeast(1)
                val curRatio = ((realCur - realMin).toFloat() / span.toFloat()).coerceIn(0.01f, 0.99f)

                val desired = when {
                    targetPercent != null -> (realMin + kotlin.math.round((span * targetPercent.coerceIn(0, 100)) / 100f).toInt()).coerceIn(realMin, realMax)
                    targetLevel != null -> targetLevel.coerceIn(realMin, realMax)
                    isRaise -> (realCur + steps.coerceAtLeast(1)).coerceIn(realMin, realMax)
                    else -> (realCur - steps.coerceAtLeast(1)).coerceIn(realMin, realMax)
                }
                val targetRatio = ((desired - realMin).toFloat() / span.toFloat()).coerceIn(0.0f, 1.0f)

                if (setSeekNodeProgressAndTap(seek, targetRatio, currentRatio01 = curRatio)) {
                    lastKnownMcuMax = realMax
                    lastKnownMcuVolume = desired
                    return true
                }
            }
            return tryTapVolumeStepButton()
        }

        mainHandler.postDelayed({
            if (!applySeekOnce()) {
                mainHandler.postDelayed({ applySeekOnce() }, 360L)
            }
        }, 360L)
        return true
    }

    /**
     * Kéo bảng điều khiển nhanh của đầu OXPRO X360 và bấm trực tiếp nút gốc
     * ("Tắt màn hình", "Dọn bộ nhớ", "Bảo vệ mắt", "Chế độ ngủ", "Dữ liệu").
     */
    fun clickQuickSettingsTile(tileLabels: List<String>, closeShadeAfter: Boolean = true): Boolean {
        val opened = openQuickSettingsPanel()
        if (!opened) return false

        fun tryClickAnyTile(): Boolean {
            for (lbl in tileLabels) {
                if (clickNodeBySpokenText(lbl)) return true
            }
            return false
        }

        mainHandler.postDelayed({
            if (tryClickAnyTile()) {
                if (closeShadeAfter) {
                    mainHandler.postDelayed({ dismissNotificationShadeSafely() }, 420L)
                }
            } else {
                // Dự phòng khi GLOBAL_ACTION_QUICK_SETTINGS không kéo được thanh thông báo OXPRO -> vuốt tay từ mép trên rồi bấm lại!
                swipeDownQuickSettingsShade()
                mainHandler.postDelayed({
                    val clicked = tryClickAnyTile()
                    if (closeShadeAfter || !clicked) {
                        mainHandler.postDelayed({ dismissNotificationShadeSafely() }, 420L)
                    }
                }, 480L)
            }
        }, 520L)
        return true
    }

    /**
     * Ưu tiên tìm thanh trượt âm lượng trong cửa sổ SystemUI / SYU / FYT / Car để không bao giờ kéo nhầm thanh tua nhạc của YouTube/Zing!
     */
    private fun findVolumeSeekBarNode(): AccessibilityNodeInfo? {
        val roots = getAllWindowRoots()
        val systemRoots = roots.filter { r ->
            val pkg = r.packageName?.toString()?.lowercase(Locale.ROOT).orEmpty()
            pkg.contains("systemui") || pkg.contains("syu") || pkg.contains("fyt") || pkg.contains("ts.") || pkg.contains("car")
        }
        val orderedRoots = if (systemRoots.isNotEmpty()) systemRoots else roots
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        orderedRoots.forEach { queue.add(it) }
        var visited = 0
        while (queue.isNotEmpty() && visited < 220) {
            val node = queue.removeFirst()
            visited++
            val cls = node.className?.toString().orEmpty()
            val vid = node.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
            if (vid.contains("brightness")) continue
            if (
                cls.contains("SeekBar", ignoreCase = true) ||
                cls.contains("Slider", ignoreCase = true) ||
                vid.contains("volume_slider") ||
                vid.contains("vol_seek") ||
                vid.contains("seekbar")
            ) {
                val rCheck = Rect()
                node.getBoundsInScreen(rCheck)
                if ((rCheck.width() > 60 && rCheck.height() > 6) || (rCheck.height() > 60 && rCheck.width() > 6)) {
                    return node
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }

    /**
     * Dự phòng tự động bấm vào video đầu tiên trên trang kết quả tìm kiếm YouTube/ReVanced
     * nếu máy không lấy được videoId trực tiếp từ mạng.
     */
    fun scheduleAutoClickFirstYouTubeResult() {
        fun tryClickFirstVideo(): Boolean {
            val root = rootInActiveWindow ?: return false
            val pkg = root.packageName?.toString().orEmpty()
            if (!YOUTUBE_PACKAGES.contains(pkg)) return false
            // Nếu video player đang phát rồi (có nút pause/player_view) -> không bấm đè!
            val hasPlayer = runCatching {
                root.findAccessibilityNodeInfosByViewId("$pkg:id/player_view").isNotEmpty() ||
                    root.findAccessibilityNodeInfosByViewId("$pkg:id/watch_player").isNotEmpty()
            }.getOrDefault(false)
            if (hasPlayer) return true

            val dm = resources.displayMetrics
            val minY = (dm.heightPixels * 0.16f).toInt()
            val maxY = (dm.heightPixels * 0.85f).toInt()
            val q = ArrayDeque<AccessibilityNodeInfo>()
            q.add(root)
            var visited = 0
            var bestNode: AccessibilityNodeInfo? = null
            var bestTop = Int.MAX_VALUE
            while (q.isNotEmpty() && visited < 260) {
                val n = q.removeFirst()
                visited++
                val vid = n.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
                val desc = n.contentDescription?.toString()?.lowercase(Locale("vi", "VN")).orEmpty()
                val txt = n.text?.toString()?.lowercase(Locale("vi", "VN")).orEmpty()
                val isAd = desc.contains("quảng cáo") || desc.contains("được tài trợ") ||
                    txt.contains("quảng cáo") || txt.contains("được tài trợ") ||
                    vid.contains("ad_") || vid.contains("promoted")
                if (isAd) continue
                val r = Rect()
                n.getBoundsInScreen(r)
                val looksLikeVideoCard = (
                    vid.contains("thumbnail") || vid.contains("video_info") || vid.contains("title") ||
                        (n.isClickable && r.width() >= (dm.widthPixels * 0.22f).toInt() && r.height() in 70..(dm.heightPixels * 0.55f).toInt())
                    ) && r.top in minY..maxY && n.isVisibleToUser &&
                    !vid.contains("search") && !vid.contains("filter") && !vid.contains("chip") && !vid.contains("tab")
                if (looksLikeVideoCard && r.top < bestTop) {
                    bestTop = r.top
                    bestNode = n
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
            }
            if (bestNode != null) {
                return clickNodeOrTapBounds(bestNode)
            }
            return false
        }

        mainHandler.postDelayed({
            if (!tryClickFirstVideo()) {
                mainHandler.postDelayed({ tryClickFirstVideo() }, 1_400L)
            }
        }, 1_550L)
    }

    /**
     * Bấm nhanh nút Phát trong Zing MP3 nếu app vừa khởi động nguội vào giao diện nhưng chưa tự phát nhạc.
     */
    fun tryClickPlayInMusicApp(targetPkg: String, queryHint: String = ""): Boolean {
        val root = rootInActiveWindow ?: return false
        val pkg = root.packageName?.toString().orEmpty()
        if (!pkg.equals(targetPkg, ignoreCase = true)) return false
        // Nếu Zing MP3 đang dừng ở màn hình gợi ý tìm kiếm có nút "Xem tất cả kết quả" -> bấm mở danh sách đầy đủ rồi bấm bài đầu tiên!
        val seeAllNode = findNodeByTextKeywords(root, listOf("xem tất cả kết quả", "tất cả kết quả", "see all results"))
        if (seeAllNode != null && seeAllNode.isVisibleToUser && clickNodeOrTapBounds(seeAllNode)) {
            mainHandler.postDelayed({
                tryClickPlayInMusicApp(targetPkg, queryHint)
            }, 1_400L)
            return true
        }
        val keywords = listOf("phát ngẫu nhiên", "phát tất cả", "tiếp tục phát", "phát ngay", "nghe ngay", "play all", "shuffle play", "play")
        val byText = findNodeByTextKeywords(root, keywords)
        if (byText != null && byText.isVisibleToUser && clickNodeOrTapBounds(byText)) {
            return true
        }
        val queryTokens = queryHint.trim().lowercase(Locale("vi", "VN"))
            .split(Regex("\\s+")).filter { it.length >= 2 }
        var firstSongMatch: AccessibilityNodeInfo? = null
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var visited = 0
        while (q.isNotEmpty() && visited < 260) {
            val n = q.removeFirst()
            visited++
            val vid = n.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
            val desc = n.contentDescription?.toString()?.lowercase(Locale("vi", "VN")).orEmpty()
            val txt = n.text?.toString()?.lowercase(Locale("vi", "VN")).orEmpty()
            if ((vid.contains("btn_play") || vid.contains("play_pause") || vid.contains("iv_play") ||
                    vid.contains("play_all") || vid.contains("fab_play") ||
                    desc == "phát" || desc == "play") && n.isVisibleToUser) {
                if (clickNodeOrTapBounds(n)) return true
            }
            if (firstSongMatch == null && queryTokens.isNotEmpty() && txt.isNotBlank() &&
                n.isVisibleToUser && n.className?.toString()?.contains("EditText", ignoreCase = true) != true) {
                val rect = Rect()
                n.getBoundsInScreen(rect)
                if (rect.top >= 170 && rect.height() in 24..220 && queryTokens.any { txt.contains(it) }) {
                    firstSongMatch = n
                }
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
        }
        if (firstSongMatch != null && clickNodeOrTapBounds(firstSongMatch)) {
            return true
        }
        return false
    }

    /**
     * Tóm tắt nhanh các nút/chữ đang hiển thị trên cửa sổ ứng dụng (dùng cho Lab Test soi UI Zing MP3).
     */
    fun dumpVisibleUiSummary(targetPkg: String): String {
        val root = rootInActiveWindow ?: return "root=null (chưa có cửa sổ)"
        val pkg = root.packageName?.toString().orEmpty()
        if (!pkg.equals(targetPkg, ignoreCase = true)) return "fgPkg=$pkg (khác $targetPkg)"
        val items = mutableListOf<String>()
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var visited = 0
        while (q.isNotEmpty() && visited < 220 && items.size < 18) {
            val n = q.removeFirst()
            visited++
            if (n.isVisibleToUser) {
                val vid = n.viewIdResourceName?.substringAfterLast('/')?.take(28).orEmpty()
                val txt = n.text?.toString()?.trim()?.take(24).orEmpty()
                val desc = n.contentDescription?.toString()?.trim()?.take(24).orEmpty()
                val label = when {
                    txt.isNotBlank() && vid.isNotBlank() -> "$txt(#$vid)"
                    desc.isNotBlank() && vid.isNotBlank() -> "@$desc(#$vid)"
                    txt.isNotBlank() -> txt
                    vid.isNotBlank() && n.isClickable -> "#$vid"
                    else -> ""
                }
                if (label.isNotBlank() && label !in items) items.add(label)
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
        }
        return "fg=$pkg | UI=[${items.joinToString(", ")}]"
    }

    /**
     * Kiểm tra trên TẤT CẢ các cửa sổ (kể cả overlay hệ thống) xem Camera 360 / AVM có đang hiển thị không.
     */
    fun hasAnyCamera360Window(): Boolean {
        val dm = resources.displayMetrics
        val minW = (dm.widthPixels * 0.55f).toInt().coerceAtLeast(360)
        val minH = (dm.heightPixels * 0.50f).toInt().coerceAtLeast(240)
        return getAllWindowRoots().any { r ->
            val p = r.packageName?.toString()?.lowercase(Locale.ROOT).orEmpty()
            val matchesPkg = p.contains("avm") || p.contains("cam360") || p.contains("camera360") ||
                p.contains("car360") || p.contains("panoram") || p.contains("backcar") ||
                (p.contains("360") && !p.contains("security") && !p.contains("qihoo") && !p.contains("launcher") && !p.contains("oxpro"))
            if (!matchesPkg) return@any false
            val bounds = Rect()
            r.getBoundsInScreen(bounds)
            bounds.width() >= minW && bounds.height() >= minH
        }
    }

    /**
     * Tìm và bấm nút Thoát / Home / Back nằm trên lớp giao diện Camera 360 (nếu phím Back hệ thống không đóng được).
     */
    fun clickCamera360ExitButton(): Boolean {
        val camRoots = getAllWindowRoots().filter { r ->
            val p = r.packageName?.toString()?.lowercase(Locale.ROOT).orEmpty()
            p.contains("avm") || p.contains("cam360") || p.contains("camera360") ||
                p.contains("car360") || p.contains("panoram") || p.contains("backcar") ||
                (p.contains("360") && !p.contains("security"))
        }
        val targets = if (camRoots.isNotEmpty()) camRoots else listOfNotNull(rootInActiveWindow)
        val keys = listOf("thoát", "exit", "back", "close", "home", "quay lại", "đóng")
        for (root in targets) {
            val byText = findNodeByTextKeywords(root, keys)
            if (byText != null && byText.isVisibleToUser && clickNodeOrTapBounds(byText)) {
                return true
            }
            val q = ArrayDeque<AccessibilityNodeInfo>()
            q.add(root)
            var visited = 0
            while (q.isNotEmpty() && visited < 160) {
                val n = q.removeFirst()
                visited++
                val vid = n.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
                if ((vid.contains("exit") || vid.contains("close") || vid.contains("back") || vid.contains("home")) &&
                    n.isVisibleToUser) {
                    if (clickNodeOrTapBounds(n)) return true
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
            }
        }
        return false
    }

    /**
     * Tự động bấm nút "Cập nhật" / "Cài đặt" trên hộp thoại PackageInstaller của Android
     * khi người dùng chủ động ra lệnh bằng giọng nói "cài đặt bản cập nhật".
     */
    fun scheduleAutoConfirmAppUpdateInstall() {
        val deadline = System.currentTimeMillis() + 12_000L
        val poll = object : Runnable {
            override fun run() {
                if (System.currentTimeMillis() > deadline) return
                val roots = getAllWindowRoots()
                val installerRoot = roots.firstOrNull { r ->
                    val p = r.packageName?.toString()?.lowercase(Locale.ROOT).orEmpty()
                    p.contains("packageinstaller") || p.contains("installer")
                }
                if (installerRoot != null) {
                    val btn = findNodeByTextKeywords(
                        installerRoot,
                        listOf("cập nhật", "cài đặt", "update", "install")
                    )
                    if (btn != null && btn.isEnabled && btn.isVisibleToUser && clickNodeOrTapBounds(btn)) {
                        return
                    }
                }
                mainHandler.postDelayed(this, 550L)
            }
        }
        mainHandler.postDelayed(poll, 750L)
    }

    private fun findSeekBarNode(): AccessibilityNodeInfo? {
        val roots = mutableListOf<AccessibilityNodeInfo>()
        rootInActiveWindow?.let { roots.add(it) }
        runCatching {
            windows?.forEach { w -> w.root?.let { roots.add(it) } }
        }
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        roots.forEach { queue.add(it) }
        var visited = 0
        while (queue.isNotEmpty() && visited < 220) {
            val node = queue.removeFirst()
            visited++
            val cls = node.className?.toString().orEmpty()
            val vid = node.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
            if (
                cls.contains("SeekBar", ignoreCase = true) ||
                cls.contains("Slider", ignoreCase = true) ||
                cls.contains("ProgressBar", ignoreCase = true) ||
                vid.contains("brightness_slider") ||
                vid.contains("seekbar") ||
                vid.contains("volume_slider")
            ) {
                val rCheck = Rect()
                node.getBoundsInScreen(rCheck)
                val validHoriz = rCheck.width() > 60 && rCheck.height() > 6
                val validVert = rCheck.height() > 60 && rCheck.width() > 6
                if (validHoriz || validVert) return node
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun getRealScreenSize(): Pair<Float, Float> {
        val dm = android.util.DisplayMetrics()
        val wm = getSystemService(android.content.Context.WINDOW_SERVICE) as? android.view.WindowManager
        if (wm != null) {
            runCatching { wm.defaultDisplay?.getRealMetrics(dm) }
        }
        if (dm.widthPixels > 0 && dm.heightPixels > 0) {
            return dm.widthPixels.toFloat() to dm.heightPixels.toFloat()
        }
        val fallback = resources.displayMetrics
        return fallback.widthPixels.toFloat() to fallback.heightPixels.toFloat()
    }

    private fun dispatchTapAt(x: Float, y: Float): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        return runCatching {
            val path = Path().apply { moveTo(x, y) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 65L)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            dispatchGesture(gesture, null, null)
        }.getOrDefault(false)
    }

    private fun dispatchDrag(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        return runCatching {
            val path = Path().apply {
                moveTo(x1, y1)
                lineTo(x2, y2)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(80L, 450L))
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            dispatchGesture(gesture, null, null)
        }.getOrDefault(false)
    }

    companion object {
        private val YOUTUBE_PACKAGES = setOf(
            "com.google.android.youtube",
            "app.revanced.android.youtube",
            "app.rvx.android.youtube",
            "com.vanced.android.youtube",
            "com.vanced.android.apps.youtube",
            "com.google.android.youtube.tv",
            "com.google.android.apps.youtube.music",
            "com.liskovsoft.smarttubetv.beta",
            "com.liskovsoft.smarttubetv.stable",
            "com.teamsmart.videomanager.tv",
            "free.tube.premium.advanced.tuber"
        )
        @Volatile
        var instance: OxproAccessibilityService? = null
            private set

        @Volatile
        var isConnected: Boolean = false
            private set

        @Volatile
        var currentForegroundPackage: String = ""
            private set
        @Volatile
        var lastDetectedKeyCode: Int = 0
        @Volatile
        var lastDetectedKeyName: String = ""
        @Volatile
        var lastDetectedKeyMs: Long = 0L
        @Volatile
        var isLearningSteeringKey: Boolean = false
        @Volatile
        var onSteeringKeyLearned: ((Int, String) -> Unit)? = null

        @Volatile
        var currentForegroundLabel: String = ""
            private set

        @Volatile
        var lastForegroundUpdateMs: Long = 0L
            private set

        private val recentAppsLock = Any()
        private val recentApps = ArrayDeque<Pair<String, String>>()

        @Volatile
        private var pendingForceStopPkg: String? = null
        @Volatile
        private var pendingForceStopStage: Int = 0
        @Volatile
        private var pendingForceStopReturnHome: Boolean = true
        @Volatile
        private var pendingForceStopExpireMs: Long = 0L
        @Volatile
        private var lastForceStopStage1Bounds: Rect? = null
        @Volatile
        private var lastForceStopScanMs: Long = 0L
        @Volatile
        private var pendingForceStopScrolledStage1: Boolean = false

        @Volatile
        var lastKnownMcuVolume: Int? = null
        var lastKnownMcuMax: Int = 36
            private set

        @Volatile
        var lastAppliedBrightnessPct: Int? = null
            private set

        fun recordAppliedBrightnessPct(pct: Int) {
            lastAppliedBrightnessPct = pct.coerceIn(5, 100)
        }

        @Volatile
        var lastCanbusDoorPopupMs: Long = 0L
            private set

        fun isCanbusDoorPopupActive(maxAgeMs: Long = 8_000L): Boolean {
            return lastCanbusDoorPopupMs > 0L && (System.currentTimeMillis() - lastCanbusDoorPopupMs) <= maxAgeMs
        }

        private val timeFmtLock = Any()
        private val timeFmtHHmm = java.text.SimpleDateFormat("HH:mm", Locale.getDefault())

        private fun formatTimeHHmm(nowMs: Long): String = synchronized(timeFmtLock) {
            timeFmtHHmm.format(java.util.Date(nowMs))
        }

        data class NotificationItem(
            val appLabel: String,
            val content: String,
            val timeStr: String,
            val timeMs: Long
        )

        private val notificationsLock = Any()
        private val recentNotifications = ArrayDeque<NotificationItem>()

        fun getRecentNotifications(limit: Int = 3): List<NotificationItem> {
            synchronized(notificationsLock) {
                return recentNotifications.take(limit)
            }
        }

        fun clearRecentNotifications(): Int {
            synchronized(notificationsLock) {
                val n = recentNotifications.size
                recentNotifications.clear()
                return n
            }
        }

        fun getRecentAppsSnapshot(limit: Int = 5): List<Pair<String, String>> {
            synchronized(recentAppsLock) {
                return recentApps.take(limit)
            }
        }
    }
}
