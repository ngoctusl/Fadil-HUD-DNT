package com.fadil.obdhud.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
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
        super.onServiceConnected()
        instance = this
        isConnected = true
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        if (instance === this) {
            instance = null
        }
        isConnected = false
        clearForceStopState()
        super.onDestroy()
    }

    override fun onInterrupt() {
        // Không cần xử lý đặc biệt
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString()?.trim().orEmpty()
        if (pkg.isBlank()) return

        val evType = event.eventType
        val activeForceStop = pendingForceStopPkg
        // Fast-path: bỏ qua ngay các sự kiện thay đổi nội dung UI dày đặc khi không cần Force-Stop và không phải YouTube
        if (activeForceStop == null && evType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && !YOUTUBE_PACKAGES.contains(pkg)) {
            return
        }

        // 1. Luồng tự động bấm "Buộc dừng" -> "OK" khi người dùng ra lệnh tắt hẳn 1 app
        val now = System.currentTimeMillis()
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

        // 1B. Tự động bấm "Bỏ qua quảng cáo" YouTube rảnh tay khi lái xe (rate-limit 1.1s, siêu nhẹ)
        if (YOUTUBE_PACKAGES.contains(pkg) && now - lastAutoSkipCheckMs >= 1_100L) {
            lastAutoSkipCheckMs = now
            if (prefs.autoSkipYouTubeAdsEnabled) {
                tryAutoSkipYouTubeAd()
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

    private fun tryAutoSkipYouTubeAd() {
        val root = rootInActiveWindow ?: return
        val knownIds = listOf(
            "com.google.android.youtube:id/skip_ad_button",
            "com.google.android.youtube:id/skip_ad_button_text",
            "com.google.android.youtube:id/modern_skip_ad_text",
            "app.revanced.android.youtube:id/skip_ad_button",
            "app.revanced.android.youtube:id/skip_ad_button_text"
        )
        for (vid in knownIds) {
            val found = runCatching { root.findAccessibilityNodeInfosByViewId(vid) }.getOrNull()?.firstOrNull()
            if (found != null && found.isEnabled && found.isVisibleToUser) {
                if (clickNodeOrParent(found)) return
            }
        }
        val textNode = findNodeByTextKeywords(root, listOf("bỏ qua quảng cáo", "bo qua quang cao", "skip ad", "skip ads"))
        if (textNode != null && textNode.isEnabled && textNode.isVisibleToUser) {
            clickNodeOrParent(textNode)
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
                        mainHandler.postDelayed({ performGlobalAction(GLOBAL_ACTION_HOME) }, 150L)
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
                        mainHandler.postDelayed({ performGlobalAction(GLOBAL_ACTION_HOME) }, 220L)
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
        val live = runCatching { rootInActiveWindow?.packageName?.toString()?.trim().orEmpty() }.getOrDefault("")
        if (live.isNotBlank() && !isIgnoredOverlayOrSystemPackage(live)) return live
        return currentForegroundPackage
    }

    fun performHomeAction(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)
    fun performBackAction(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)
    fun performRecentsAction(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)
    fun performNotificationsAction(): Boolean = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
    fun performQuickSettingsAction(): Boolean = performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
    fun performSplitScreenAction(): Boolean = performGlobalAction(GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN)

    fun performScreenshotAction(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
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
        return false
    }

    /**
     * Đọc nhanh tối đa [maxItems] dòng chữ chính đang hiển thị trên màn hình hiện tại.
     */
    fun readVisibleScreenSummary(maxItems: Int = 6): String {
        val root = rootInActiveWindow ?: return ""
        val items = LinkedHashSet<String>()
        collectReadableTexts(root, items, maxItems)
        return items.joinToString(", ")
    }

    private fun collectReadableTexts(
        node: AccessibilityNodeInfo?,
        out: LinkedHashSet<String>,
        maxItems: Int,
        depth: Int = 0,
        visited: IntArray = intArrayOf(0)
    ) {
        if (node == null || out.size >= maxItems || depth > 24 || visited[0] >= 260) return
        visited[0]++
        val txt = node.text?.toString()?.trim().orEmpty()
        if (txt.length in 2..48 && !txt.all { it.isDigit() || it == ':' || it == '/' || it == '.' }) {
            out.add(txt)
        }
        if (out.size >= maxItems) return
        for (i in 0 until node.childCount) {
            collectReadableTexts(node.getChild(i), out, maxItems, depth + 1, visited)
            if (out.size >= maxItems || visited[0] >= 260) break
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
    private fun dismissNotificationShadeSafely() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)) return
        }
        // Chỉ bấm Back nếu bảng thông báo nhanh (SystemUI / SeekBar) vẫn đang mở, tránh thoát nhầm bản đồ
        val curPkg = rootInActiveWindow?.packageName?.toString().orEmpty()
        if (curPkg == "com.android.systemui" || findSeekBarNode() != null) {
            performGlobalAction(GLOBAL_ACTION_BACK)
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

    private fun setSeekNodeProgressAndTap(seekNode: AccessibilityNodeInfo, ratio01: Float): Boolean {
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
        // 2. Chạm + kéo nhẹ trên thanh trượt (hỗ trợ CẢ thanh ngang lẫn thanh dọc) để ROM OEM Topway/FYT cập nhật MCU ngay
        val rect = Rect()
        seekNode.getBoundsInScreen(rect)
        val isVertical = rect.height() > rect.width()
        if (isVertical) {
            if (rect.height() <= 40 || rect.width() <= 6) return false
            val pad = (rect.height() * 0.05f)
            val usableH = (rect.height() - pad * 2f).coerceAtLeast(10f)
            val targetY = (rect.bottom - pad - usableH * clampedRatio).coerceIn(rect.top + 6f, rect.bottom - 6f)
            val targetX = rect.centerX().toFloat()
            val startY = (targetY + 18f).coerceIn(rect.top + 4f, rect.bottom - 4f)
            dispatchDrag(targetX, startY, targetX, targetY, 130L)
            return true
        }
        if (rect.width() <= 40 || rect.height() <= 6) return false
        val pad = (rect.width() * 0.04f)
        val usableW = (rect.width() - pad * 2f).coerceAtLeast(10f)
        val targetX = (rect.left + pad + usableW * clampedRatio).coerceIn(rect.left + 6f, rect.right - 6f)
        val targetY = rect.centerY().toFloat()
        val startX = (targetX - 18f).coerceIn(rect.left + 4f, rect.right - 4f)
        dispatchDrag(startX, targetY, targetX, targetY, 130L)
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
                val rect = Rect()
                n.getBoundsInScreen(rect)
                if (rect.top in 0..120 && rect.bottom in 10..150) {
                    if (vid.contains("vol") || vid.contains("sound") || vid.contains("audio")) {
                        return n
                    }
                }
                for (i in 0 until n.childCount) {
                    n.getChild(i)?.let { q.add(it) }
                }
            }
        }
        // Dự phòng: tìm số nguyên 0..40 nằm góc phải thanh trạng thái (như "12" cạnh biểu tượng loa trên OXPRO X360)
        for (r in roots) {
            val pkg = r.packageName?.toString().orEmpty()
            if (!pkg.contains("systemui", ignoreCase = true) && !pkg.contains("launcher", ignoreCase = true)) continue
            val q = ArrayDeque<AccessibilityNodeInfo>()
            q.add(r)
            var visited = 0
            while (q.isNotEmpty() && visited < 160) {
                val n = q.removeFirst()
                visited++
                val txt = n.text?.toString()?.trim().orEmpty()
                val num = txt.toIntOrNull()
                if (num != null && num in 0..40 && txt.length <= 2) {
                    val rect = Rect()
                    n.getBoundsInScreen(rect)
                    if (rect.top in 0..100 && rect.left >= (w * 0.55f).toInt()) {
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
    fun setMcuVolumeViaStatusBar(targetLevel: Int?, isRaise: Boolean, steps: Int): Boolean {
        val volNode = findStatusBarVolumeNode()
        val currentMcu = readStatusBarVolume() ?: 12
        val maxMcu = 36
        val desired = (targetLevel ?: if (isRaise) currentMcu + steps else currentMcu - steps).coerceIn(0, maxMcu)

        val openedPopup = if (volNode != null) {
            clickNodeOrTapBounds(volNode)
        } else {
            // Dự phòng khi app toàn màn hình ẩn thanh trạng thái: bật popup âm lượng hệ thống bằng FLAG_SHOW_UI
            runCatching {
                val am = getSystemService(android.content.Context.AUDIO_SERVICE) as? android.media.AudioManager
                am?.adjustStreamVolume(
                    android.media.AudioManager.STREAM_MUSIC,
                    android.media.AudioManager.ADJUST_SAME,
                    android.media.AudioManager.FLAG_SHOW_UI
                )
                am != null
            }.getOrDefault(false)
        }
        if (!openedPopup) return false

        fun applySeekOnce(): Boolean {
            val seek = findSeekBarNode() ?: return false
            if (setSeekNodeProgressAndTap(seek, desired.toFloat() / maxMcu.toFloat())) {
                lastKnownMcuVolume = desired
                return true
            }
            return false
        }

        mainHandler.postDelayed({
            if (!applySeekOnce()) {
                mainHandler.postDelayed({ applySeekOnce() }, 380L)
            }
        }, 380L)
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

    private fun dispatchTapAt(x: Float, y: Float) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        runCatching {
            val path = Path().apply { moveTo(x, y) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 65L)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            dispatchGesture(gesture, null, null)
        }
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
            "com.vanced.android.youtube",
            "com.google.android.youtube.tv",
            "com.liskovsoft.smarttubetv.beta"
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
            private set

        @Volatile
        var lastAppliedBrightnessPct: Int? = null
            private set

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
