package com.fadil.obdhud.ui

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.os.IBinder
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.fadil.obdhud.R
import com.fadil.obdhud.data.AlertLevel
import com.fadil.obdhud.data.ConnectionState
import com.fadil.obdhud.data.CustomPidConfig
import com.fadil.obdhud.assistant.GeminiWebViewActivity
import com.fadil.obdhud.data.DateReminderHelper
import com.fadil.obdhud.data.DriveMood
import com.fadil.obdhud.data.FuelLedgerRepository
import com.fadil.obdhud.data.DtcItem
import com.fadil.obdhud.dtc.DtcOfflineRepository
import com.fadil.obdhud.data.PrefsManager
import com.fadil.obdhud.data.TelemetryData
import com.fadil.obdhud.data.TripStats
import com.fadil.obdhud.databinding.ActivityMainBinding
import com.fadil.obdhud.data.EdgeLedMode
import com.fadil.obdhud.service.ObdForegroundService
import com.fadil.obdhud.updater.AppUpdater
import com.fadil.obdhud.updater.UpdateDialogHelper
import com.fadil.obdhud.updater.UpdatePhase
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: PrefsManager
    private var obdService: ObdForegroundService? = null
    private var isBound = false
    private var collectJobs = mutableListOf<Job>()
    private var lastScannedDtcItems: List<DtcItem> = emptyList()
    private val offlineDtcRepo by lazy { DtcOfflineRepository(this) }
    private var lastDtcText: String = "Kho 247 mã lỗi & hướng dẫn xử lý offline (Fadil/GM/CVT). Bấm 'Quét lỗi' khi cắm Vgate hoặc 'Tra mã' để tra cứu ngay."
    private var showingAlertLogTab = false
    private var updatePromptShown = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        startAndBindObdService()
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? ObdForegroundService.LocalBinder ?: return
            obdService = binder.getService()
            isBound = true
            observeServiceFlows()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            isBound = false
            obdService = null
            collectJobs.forEach { it.cancel() }
            collectJobs.clear()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = PrefsManager(this)

        // Kiểm tra chế độ chạy ngầm TRƯỚC setContentView() để không bao giờ nháy hay hiện full giao diện
        // khi đầu OXPRO tự khởi chạy ứng dụng lúc bật khóa / khởi động xe.
        if (shouldAutoHideLaunch(intent, fromOnCreate = true)) {
            startSilentBackgroundServiceAndClose(showHintToast = !ObdForegroundService.isRunning)
            return
        }

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.gaugeEct.configure("NƯỚC LÀM MÁT", "°C", 40f, 120f)
        binding.gaugeVolt.configure("ĐIỆN ÁP HỆ THỐNG", "V", 10.5f, 15.5f)

        setupButtons()
        observeAppUpdates()
        requestRuntimePermissionsIfNeeded()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (shouldAutoHideLaunch(intent, fromOnCreate = false)) {
            startSilentBackgroundServiceAndClose(showHintToast = false)
        }
    }

    private fun shouldAutoHideLaunch(launchIntent: Intent?, fromOnCreate: Boolean): Boolean {
        if (!prefs.autoStartOnBoot || !prefs.silentAutoStartHideUi) return false
        if (launchIntent?.getBooleanExtra(EXTRA_USER_EXPLICIT_OPEN, false) == true) return false
        // Chưa có quyền Hiển thị trên ứng dụng khác -> PHẢI mở giao diện chính để người dùng cấp quyền
        if (!Settings.canDrawOverlays(this)) return false

        // 1. Khởi động nguội (cold boot) trong 3 phút đầu: ẩn giao diện 1 lần duy nhất
        if (!handledSilentBootThisProcess && SystemClock.elapsedRealtime() < 180_000L) {
            handledSilentBootThisProcess = true
            return true
        }

        // 2. Đầu OXPRO vừa tỉnh dậy từ ngủ sâu S3 (ACC ON) trong 25 giây gần nhất: ẩn 1 lần mỗi lượt bật khóa
        val wakeMs = ObdForegroundService.lastAccWakeMs
        if (wakeMs > 0L && wakeMs != lastHandledAccWakeMs && System.currentTimeMillis() - wakeMs <= 25_000L) {
            lastHandledAccWakeMs = wakeMs
            return true
        }

        // 3. Chỉ ẩn tự động khi đầu màn hình ô tô màn rộng (landscape >= 500dp) tự khởi chạy không qua bấm icon;
        // trên điện thoại (như HyperOS/MIUI có sourceBounds == null khi bấm icon) luôn mở giao diện ngay.
        val isCarHeadUnitScreen = resources.configuration.smallestScreenWidthDp >= 500 &&
            resources.displayMetrics.widthPixels > resources.displayMetrics.heightPixels
        if (isCarHeadUnitScreen && fromOnCreate && !ObdForegroundService.isRunning && launchIntent?.sourceBounds == null && !handledSilentServiceStartThisProcess) {
            handledSilentServiceStartThisProcess = true
            return true
        }

        return false
    }

    private fun startSilentBackgroundServiceAndClose(showHintToast: Boolean) {
        runCatching {
            ContextCompat.startForegroundService(
                this,
                Intent(this, ObdForegroundService::class.java).setAction(ObdForegroundService.ACTION_ACC_WAKE)
            )
        }
        if (showHintToast) {
            Toast.makeText(
                this,
                "Fadil HUD đang chạy ngầm — chạm giữ thanh HUD hoặc bấm icon lần nữa để mở cài đặt",
                Toast.LENGTH_SHORT
            ).show()
        }
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    override fun onStart() {
        super.onStart()
        if (isFinishing) return
        bindService(Intent(this, ObdForegroundService::class.java), serviceConnection, Context.BIND_AUTO_CREATE)
        ObdForegroundService.onAccWakeAutoHideUi = {
            if (!isFinishing && !isDestroyed && prefs.autoStartOnBoot && prefs.silentAutoStartHideUi) {
                lastHandledAccWakeMs = ObdForegroundService.lastAccWakeMs
                finish()
                @Suppress("DEPRECATION")
                overridePendingTransition(0, 0)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (isFinishing) return
        val wakeMs = ObdForegroundService.lastAccWakeMs
        if (prefs.autoStartOnBoot && prefs.silentAutoStartHideUi &&
            wakeMs > 0L && wakeMs != lastHandledAccWakeMs &&
            System.currentTimeMillis() - wakeMs <= 25_000L
        ) {
            lastHandledAccWakeMs = wakeMs
            finish()
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    override fun onStop() {
        ObdForegroundService.onAccWakeAutoHideUi = null
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
        }
        collectJobs.forEach { it.cancel() }
        collectJobs.clear()
        super.onStop()
    }

    private fun observeAppUpdates() {
        AppUpdater.schedulePeriodicBackgroundCheck(this)
        AppUpdater.checkInBackgroundIfDue(this)
        lifecycleScope.launch {
            AppUpdater.state.collect { st ->
                if ((st.phase == UpdatePhase.READY_TO_INSTALL || st.phase == UpdatePhase.AVAILABLE) && !updatePromptShown) {
                    updatePromptShown = true
                    UpdateDialogHelper.show(this@MainActivity)
                }
            }
        }
    }

    private fun setupButtons() {
        binding.btnConnectToggle.setOnClickListener {
            val svc = obdService ?: run { startAndBindObdService(); return@setOnClickListener }
            if (svc.connectionState.value == ConnectionState.DISCONNECTED || svc.connectionState.value == ConnectionState.ERROR) {
                svc.startConnection()
            } else {
                svc.stopConnection()
            }
        }

        binding.btnToggleOverlay.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "Vui lòng cấp quyền hiển thị trên ứng dụng khác", Toast.LENGTH_LONG).show()
                runCatching {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                }.onFailure {
                    Toast.makeText(this, "Đầu Android không mở được mục Cấp quyền hiển thị nổi, vui lòng bật thủ công trong Cài đặt.", Toast.LENGTH_LONG).show()
                }
                return@setOnClickListener
            }
            val svc = obdService ?: run { startAndBindObdService(); return@setOnClickListener }
            val nowShowing = !svc.isOverlayShowing()
            svc.setOverlayVisible(nowShowing)
            binding.btnToggleOverlay.text = if (nowShowing) "Ẩn HUD" else "HUD nổi"
        }

        binding.btnDemoToggle.setOnClickListener {
            val svc = obdService ?: return@setOnClickListener
            val running = svc.toggleDemoMode()
            binding.btnDemoToggle.text = if (running) "Tắt Demo" else "Mô phỏng"
            Toast.makeText(
                this,
                if (running) "Đang mô phỏng leo đèo (tự test HUD & giọng nói)" else "Đã tắt chế độ mô phỏng",
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.btnGarageReport.setOnClickListener { showGarageReportDialog() }
        binding.btnMonthlyReport.setOnClickListener {
            val report = obdService?.getMonthlyTripReport() ?: "Chưa kết nối dịch vụ OBD"
            AlertDialog.Builder(this)
                .setTitle("Sổ chuyến đi & Chi phí xăng")
                .setMessage(report)
                .setPositiveButton("Đóng", null)
                .setNeutralButton("⛽ Sổ xăng & VE") { _, _ -> showFuelLedgerDialog() }
                .setNegativeButton("⛽ Ghi đổ xăng") { _, _ -> showAddFuelFillUpDialog() }
                .show()
        }

        binding.btnResetTrip.setOnClickListener {
            obdService?.resetTrip()
            Toast.makeText(this, "Đã đặt lại thống kê hành trình", Toast.LENGTH_SHORT).show()
        }

        binding.btnTabDtc.setOnClickListener {
            showingAlertLogTab = false
            binding.rowDtcActions.visibility = View.VISIBLE
            binding.tvDtcOutput.text = lastDtcText
        }

        binding.btnTabAlerts.setOnClickListener {
            showingAlertLogTab = true
            binding.rowDtcActions.visibility = View.GONE
            renderAlertLog(obdService?.tripStats?.value ?: TripStats())
        }

        binding.btnScanDtc.setOnClickListener { runDtcScan() }
        binding.btnLookupDtc.setOnClickListener { showOfflineDtcLookupDialog() }
        binding.btnClearDtc.setOnClickListener { showClearDtcConfirmDialog() }
        binding.btnCustomPid.setOnClickListener { showCustomPidDialog() }
        binding.btnDriveMood.text = prefs.driveMood.shortLabel
        binding.btnDriveMood.setOnClickListener {
            val all = DriveMood.entries
            val next = all[(all.indexOf(prefs.driveMood) + 1) % all.size]
            prefs.applyDriveMood(next)
            binding.btnDriveMood.text = next.shortLabel
            startService(Intent(this, ObdForegroundService::class.java).setAction(ObdForegroundService.ACTION_APPLY_MOOD))
            startService(
                Intent(this, ObdForegroundService::class.java)
                    .setAction(ObdForegroundService.ACTION_SPEAK_TEXT)
                    .putExtra(ObdForegroundService.EXTRA_SPEAK_TEXT, "Dạ em đổi sang không gian ${next.labelVi} rồi đấy ạ!")
            )
            Toast.makeText(this, "Đã chuyển chế độ: ${next.labelVi}", Toast.LENGTH_SHORT).show()
        }
        binding.btnOpenCopilot.setOnClickListener {
            startActivity(Intent(this, GeminiWebViewActivity::class.java))
        }
        binding.btnSettings.setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
    }

    private fun requestRuntimePermissionsIfNeeded() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.BLUETOOTH_SCAN)
            }
        }
        if (true) {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
        }
        if (prefs.edgeLedEnabled && prefs.usesAnyMusicAudio()) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.RECORD_AUDIO)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (needed.isNotEmpty()) permissionLauncher.launch(needed.toTypedArray()) else startAndBindObdService()
    }

    private fun startAndBindObdService() {
        val intent = Intent(this, ObdForegroundService::class.java).apply {
            action = ObdForegroundService.ACTION_START
        }
        ContextCompat.startForegroundService(this, intent)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    private fun observeServiceFlows() {
        val svc = obdService ?: return
        collectJobs.forEach { it.cancel() }
        collectJobs.clear()

        binding.btnToggleOverlay.text = if (svc.isOverlayShowing()) "Ẩn HUD" else "HUD nổi"
        binding.btnDemoToggle.text = if (svc.isDemoRunning()) "Tắt Demo" else "Mô phỏng"

        collectJobs += lifecycleScope.launch {
            svc.connectionState.collect { state ->
                val dot = when (state) {
                    ConnectionState.CONNECTED -> "●"
                    ConnectionState.DEMO -> "◆"
                    else -> "○"
                }
                binding.tvConnState.text = "$dot ${state.labelVi}"
                binding.btnConnectToggle.text =
                    if (state == ConnectionState.DISCONNECTED || state == ConnectionState.ERROR) "Kết nối" else "Ngắt"
            }
        }

        collectJobs += lifecycleScope.launch {
            svc.statusDetail.collect { detail -> binding.tvConnDetail.text = detail }
        }

        collectJobs += lifecycleScope.launch {
            svc.telemetry.collect { data -> renderTelemetry(data) }
        }

        collectJobs += lifecycleScope.launch {
            svc.tripStats.collect { stats ->
                renderTripStats(stats)
                if (showingAlertLogTab) renderAlertLog(stats)
            }
        }
    }

    private fun renderTelemetry(data: TelemetryData) {
        val ect = data.coolantTempC
        val ectColor = when {
            ect == null -> 0xFF38BDF8.toInt()
            ect >= prefs.ectDangerTempC -> 0xFFEF4444.toInt()
            ect >= prefs.ectWarnTempC -> 0xFFF59E0B.toInt()
            else -> 0xFF38BDF8.toInt()
        }
        binding.gaugeEct.setValue(ect?.toFloat(), ect?.toString() ?: "--", ectColor)

        val volt = data.voltageV
        val voltColor = when {
            volt == null -> 0xFF4ADE80.toInt()
            volt > prefs.voltRunningMax || volt < prefs.voltAccMin -> 0xFFEF4444.toInt()
            (data.rpm ?: 0) > 350 && volt < prefs.voltRunningMin -> 0xFFF59E0B.toInt()
            else -> 0xFF4ADE80.toInt()
        }
        binding.gaugeVolt.setValue(
            volt?.toFloat(),
            volt?.let { String.format(Locale.US, "%.1f", it) } ?: "--",
            voltColor
        )

        if (data.isOxproStandalone) {
            binding.tvConnState.text = "📡 OXPRO Thông minh (Offline)"
            val cpuStr = data.headUnitTempC?.let { "CPU ${it}°C" } ?: "GPS"
            val dirStr = data.headingVi.ifBlank { "--" }
            val accStr = data.gpsAccuracyM?.let { "±${it}m" } ?: "--"
            binding.tvRiseRate.text = "$cpuStr • Hướng: $dirStr • GPS $accStr"
            binding.tvRpmVal.text = String.format(Locale.US, "%.2fg", data.gForce)
            if (ect == null && data.headUnitTempC != null) {
                val huColor = if (data.headUnitTempC >= 80) 0xFFEF4444.toInt() else 0xFF38BDF8.toInt()
                binding.gaugeEct.setValue(data.headUnitTempC.toFloat(), "${data.headUnitTempC}", huColor)
            }
        } else {
            binding.tvRiseRate.text = String.format(Locale.US, "dT/dt: %+.1f°C/phút", data.ectRiseRatePerMin)
            binding.tvRpmVal.text = data.rpm?.toString() ?: "--"
        }
        binding.tvSpeedVal.text = data.speedKmh?.let { "$it km/h" } ?: "--"

        val loadStr = data.engineLoadPct?.let { String.format(Locale.US, "%.0f%%", it) } ?: "--"
        val thrStr = data.throttlePct?.let { String.format(Locale.US, "%.0f%%", it) } ?: "--"
        binding.tvLoadThrottleVal.text = "$loadStr / $thrStr"

        val iatStr = data.intakeTempC?.let { "${it}°C" } ?: "--"
        val mapStr = data.mapKpa?.let { "${it}kPa" } ?: "--"
        binding.tvIatMapVal.text = "$iatStr / $mapStr"

        val stft = data.stftPct?.let { String.format(Locale.US, "%+.1f", it) } ?: "--"
        val ltft = data.ltftPct?.let { String.format(Locale.US, "%+.1f", it) } ?: "--"
        binding.tvFuelTrimVal.text = "ST:$stft | LT:$ltft"

        binding.tvCustomVal.text = if (prefs.customPidConfig.enabled || data.customPidValue != null) {
            val v = data.customPidValue?.let { String.format(Locale.US, "%.1f%s", it, data.customPidUnit) } ?: "--"
            "${data.customPidLabel.ifBlank { prefs.customPidConfig.name }}: $v"
        } else {
            "Chưa bật"
        }

        val alertColor = when (data.alertLevel) {
            AlertLevel.DANGER -> 0xFFB91C1C.toInt()
            AlertLevel.WARNING -> 0xFFB45309.toInt()
            AlertLevel.NORMAL -> 0xFF162033.toInt()
        }
        if (prefs.fuelEcoEnabled) {
            binding.tvFuelInstantVal.text = data.instantFuelLPer100Km?.let {
                String.format(Locale.US, "%.1f L/100km", it)
            } ?: data.instantFuelLPerHour?.let {
                String.format(Locale.US, "%.1f L/giờ", it)
            } ?: "-- L/100km"
            val costK = data.tripFuelCostVnd / 1000L
            val costStr = if (costK >= 1L) "${costK}k đ" else "${data.tripFuelCostVnd}đ"
            binding.tvFuelEcoVal.text = String.format(Locale.US, "%.2fL (%s) • Eco %d", data.tripFuelLiters, costStr, data.ecoScore)
        } else {
            binding.tvFuelInstantVal.text = "Đã tắt"
            binding.tvFuelEcoVal.text = "Đã tắt"
        }

        if (prefs.altitudeSlopeEnabled) {
            val altStr = data.altitudeM?.let { "${it}m" } ?: "--m"
            val slpStr = data.slopePct?.let { String.format(Locale.US, "%+.1f%%", it) } ?: "--%"
            binding.tvAltSlopeVal.text = "$altStr / $slpStr"
        } else {
            binding.tvAltSlopeVal.text = "Đã tắt"
        }

        binding.cardHealthScore.visibility = if (prefs.healthScoreEnabled) View.VISIBLE else View.GONE
        if (prefs.healthScoreEnabled) {
            val hScore = data.vehicleHealthScore
            binding.tvHealthBadge.text = "${hScore}%"
            val hColor = when {
                hScore >= 85 -> 0xFF4ADE80.toInt()
                hScore >= 65 -> 0xFFF59E0B.toInt()
                else -> 0xFFEF4444.toInt()
            }
            binding.tvHealthBadge.setTextColor(hColor)
            binding.tvHealthSummary.text = data.vehicleHealthSummary
        }

        binding.cardAlertStatus.setCardBackgroundColor(alertColor)
        binding.tvAlertBanner.text = data.activeAlertText.ifBlank { "Hệ thống vận hành bình thường" }
    }

    private fun renderTripStats(stats: TripStats) {
        binding.sparklineEct.setData(stats.ectHistory, prefs.ectWarnTempC)
        val dist = String.format(Locale.US, "%.1f km", stats.distanceKm)
        val mins = stats.durationSec / 60L
        val peakEct = stats.peakEctC?.let { "${it}°C" } ?: "--"
        val voltRange = if (stats.minVoltV != null && stats.maxVoltV != null) {
            String.format(Locale.US, "%.1f–%.1fV", stats.minVoltV, stats.maxVoltV)
        } else "--"
        binding.tvTripSummary.text =
            "Hành trình: $dist (${mins}p)  •  Đỉnh nước: $peakEct  •  Áp: $voltRange  •  Đỉnh RPM: ${stats.peakRpm ?: "--"}"
    }

    private fun renderAlertLog(stats: TripStats) {
        val logsPart = if (stats.alertLog.isEmpty()) "Chưa có cảnh báo nào trong chuyến đi này." else stats.alertLog.joinToString("\n")
        val csvPart = obdService?.getCsvLogsInfo() ?: ""
        binding.tvDtcOutput.text = "$logsPart\n\n=== NHẬT KÝ CSV ===\n$csvPart"
    }

    private fun runDtcScan() {
        val svc = obdService ?: return
        showingAlertLogTab = false
        binding.tvDtcOutput.text = "Đang quét mã lỗi (Mode 03 & Mode 07)..."
        lifecycleScope.launch {
            val res = svc.scanDtcCodes()
            if (res.errorMessage != null) {
                lastDtcText = "Lỗi quét DTC: ${res.errorMessage}"
                binding.tvDtcOutput.text = lastDtcText
                lastScannedDtcItems = emptyList()
                return@launch
            }
            val all = res.storedCodes + res.pendingCodes
            lastScannedDtcItems = all
            lastDtcText = if (all.isEmpty()) {
                "Không phát hiện mã lỗi động cơ (Mode 03 & 07 sạch)."
            } else {
                buildString {
                    if (res.storedCodes.isNotEmpty()) {
                        appendLine("=== LỖI ĐÃ LƯU (Mode 03) ===")
                        res.storedCodes.forEach { append(formatDtcItemOffline(it)) }
                    }
                    if (res.pendingCodes.isNotEmpty()) {
                        appendLine("=== LỖI CHỜ (Mode 07) ===")
                        res.pendingCodes.forEach { append(formatDtcItemOffline(it)) }
                    }
                }.trim()
            }
            binding.tvDtcOutput.text = lastDtcText
        }
    }

    private fun formatDtcItemOffline(item: DtcItem): String = buildString {
        appendLine("• ${item.code} [${item.severity}]: ${item.titleVi}")
        if (item.canDriveVi.isNotBlank()) appendLine("  Khuyến cáo: ${item.canDriveVi}")
        if (item.descriptionVi.isNotBlank()) appendLine("  Nguyên nhân: ${item.descriptionVi}")
        if (item.actionVi.isNotBlank()) appendLine("  Cách xử lý: ${item.actionVi}")
        appendLine()
    }

    private fun showOfflineDtcLookupDialog() {
        val input = EditText(this).apply {
            hint = "Nhập mã (VD: P0597, P0868, P1682) hoặc từ khóa (VD: quạt, CVT, ắc quy)"
            setSingleLine(true)
            setPadding(36, 28, 36, 28)
        }
        AlertDialog.Builder(this)
            .setTitle("Tra cứu kho ${offlineDtcRepo.totalCount()} mã lỗi Offline")
            .setMessage("Tra nhanh nguyên nhân & hướng dẫn xử lý cho VinFast Fadil (không cần mạng):")
            .setView(input)
            .setNegativeButton("Đóng", null)
            .setPositiveButton("Tra cứu") { _, _ ->
                val q = input.text?.toString()?.trim().orEmpty()
                if (q.isBlank()) return@setPositiveButton
                val found = offlineDtcRepo.search(q, limit = 15)
                showingAlertLogTab = false
                binding.rowDtcActions.visibility = View.VISIBLE
                lastDtcText = if (found.isEmpty()) {
                    "Không tìm thấy mã/từ khóa '$q' trong kho offline."
                } else {
                    buildString {
                        appendLine("=== KẾT QUẢ TRA CỨU OFFLINE ('$q') ===")
                        found.forEach { append(formatDtcItemOffline(it)) }
                    }.trim()
                }
                binding.tvDtcOutput.text = lastDtcText
            }
            .show()
    }

    private fun showClearDtcConfirmDialog() {
        AlertDialog.Builder(this)
            .setTitle("Xác nhận xóa mã lỗi (Mode 04)")
            .setMessage("Thao tác này sẽ xóa toàn bộ mã lỗi động cơ và tắt đèn Check Engine (nên thực hiện khi xe dừng hẳn, bật khóa ON và tắt máy). Bạn có chắc chắn muốn xóa?")
            .setNegativeButton("Hủy", null)
            .setPositiveButton("Xóa mã lỗi") { _, _ ->
                val svc = obdService ?: return@setPositiveButton
                lifecycleScope.launch {
                    val msg = svc.clearDtcCodes().fold(onSuccess = { it }, onFailure = { "Xóa lỗi thất bại: ${it.message}" })
                    lastDtcText = msg
                    binding.tvDtcOutput.text = msg
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                }
            }
            .show()
    }

    private fun showCustomPidDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_custom_pid, null)
        val swEnable = view.findViewById<Switch>(R.id.swCustomPidEnable)
        val etName = view.findViewById<EditText>(R.id.etCustomPidName)
        val etHeader = view.findViewById<EditText>(R.id.etCustomPidHeader)
        val etCmd = view.findViewById<EditText>(R.id.etCustomPidCmd)
        val etFormula = view.findViewById<EditText>(R.id.etCustomPidFormula)
        val etUnit = view.findViewById<EditText>(R.id.etCustomPidUnit)
        val tvTestResult = view.findViewById<TextView>(R.id.tvCustomPidTestResult)

        val current = prefs.customPidConfig
        swEnable.isChecked = current.enabled
        etName.setText(current.name)
        etHeader.setText(current.header)
        etCmd.setText(current.command)
        etFormula.setText(current.formula)
        etUnit.setText(current.unit)

        val dialog = AlertDialog.Builder(this)
            .setTitle("PID Mở rộng tùy chỉnh (VD: Dầu CVT 221940)")
            .setView(view)
            .setNeutralButton("Quét PID ẩn tự động", null)
            .setNegativeButton("Thử đọc mã này", null)
            .setPositiveButton("Lưu") { _, _ ->
                prefs.customPidConfig = CustomPidConfig(
                    enabled = swEnable.isChecked,
                    name = etName.text.toString(),
                    header = etHeader.text.toString(),
                    command = etCmd.text.toString(),
                    formula = etFormula.text.toString(),
                    unit = etUnit.text.toString()
                )
                startService(Intent(this, ObdForegroundService::class.java).setAction(ObdForegroundService.ACTION_REFRESH_PREFS))
                Toast.makeText(this, "Đã lưu PID mở rộng", Toast.LENGTH_SHORT).show()
            }
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                val cfg = CustomPidConfig(
                    enabled = true,
                    name = etName.text.toString(),
                    header = etHeader.text.toString(),
                    command = etCmd.text.toString(),
                    formula = etFormula.text.toString(),
                    unit = etUnit.text.toString()
                )
                tvTestResult.text = "Đang gửi ${cfg.command}..."
                lifecycleScope.launch {
                    val svc = obdService ?: return@launch
                    val (raw, parsed) = svc.testCustomPid(cfg)
                    tvTestResult.text = "Phản hồi thô: $raw\nGiá trị tính được: ${parsed ?: "Không giải mã được"}"
                }
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                tvTestResult.text = "Đang quét danh sách PID ẩn cho Fadil / Opel Karl..."
                lifecycleScope.launch {
                    val svc = obdService ?: return@launch
                    val results = svc.scanHiddenPids()
                    val found = results.filter { it.supported }
                    if (found.isEmpty()) {
                        tvTestResult.text = "Không có PID mở rộng nào phản hồi trên adapter/chế độ hiện tại."
                    } else {
                        val first = found.first().candidate.config
                        swEnable.isChecked = true
                        etName.setText(first.name)
                        etHeader.setText(first.header)
                        etCmd.setText(first.command)
                        etFormula.setText(first.formula)
                        etUnit.setText(first.unit)
                        tvTestResult.text = "Tìm thấy ${found.size} PID hỗ trợ:\n" +
                            found.joinToString("\n") { "• ${it.candidate.config.name} (${it.candidate.config.command}) = ${it.parsedValue}" }
                    }
                }
            }
        }
        dialog.show()
    }

    private fun showGarageReportDialog() {
        val data = obdService?.telemetry?.value
        val stats = obdService?.tripStats?.value
        val inspLeft = DateReminderHelper.daysRemaining(prefs.inspectionDueDate)
        val insLeft = DateReminderHelper.daysRemaining(prefs.insuranceDueDate)
        val oilSince = (prefs.totalOdoKm - prefs.lastOilChangeKm).coerceAtLeast(0f).toInt()
        val cvtSince = (prefs.totalOdoKm - prefs.lastCvtChangeKm).coerceAtLeast(0f).toInt()
        val report = buildString {
            appendLine("Xe: VinFast Fadil 2019 (1.4L CVT)")
            appendLine("Chế độ khoang lái: ${prefs.driveMood.labelVi}")
            appendLine("Điểm sức khỏe hiện tại: ${data?.vehicleHealthScore ?: 100}/100")
            appendLine("Đỉnh nhiệt độ nước làm mát: ${stats?.peakEctC?.let { "$it°C" } ?: "--"}")
            appendLine("Điện áp thấp nhất khi đề nổ (Cranking): ${data?.crankingMinVoltV?.let { String.format(Locale.US, "%.2fV", it) } ?: "--"}")
            appendLine("Độ lệch hòa khí (STFT / LTFT): ${data?.stftPct?.let { String.format(Locale.US, "%+.1f%%", it) } ?: "--"} / ${data?.ltftPct?.let { String.format(Locale.US, "%+.1f%%", it) } ?: "--"}")
            appendLine("Số mã lỗi đã quét gần nhất: ${lastScannedDtcItems.size}")
            appendLine("Dầu máy đã đi: $oilSince / ${prefs.oilIntervalKm} km")
            appendLine("Dầu hộp số CVT đã đi: $cvtSince / ${prefs.cvtIntervalKm} km")
            appendLine("Hạn đăng kiểm: ${inspLeft?.let { "còn $it ngày" } ?: "chưa đặt"} (${prefs.inspectionDueDate.ifBlank { "--" }})")
            appendLine("Hạn bảo hiểm TNDS: ${insLeft?.let { "còn $it ngày" } ?: "chưa đặt"} (${prefs.insuranceDueDate.ifBlank { "--" }})")
            val t60 = stats?.best0To60Sec?.let { String.format(Locale.US, "%.1fs", it) } ?: "--"
            val t100 = stats?.best0To100Sec?.let { String.format(Locale.US, "%.1fs", it) } ?: "--"
            appendLine("Tăng tốc tốt nhất chuyến này: 0-60: $t60 | 0-100: $t100")
            val cpuStr = data?.headUnitTempC?.let { "${it}°C" } ?: "--"
            val ramStr = data?.freeRamPct?.let { "${it}% trống" } ?: "--"
            val gpsStr = data?.gpsAccuracyM?.let { "±${it}m" } ?: "--"
            val peakG = String.format(Locale.US, "Phanh %.2fg / Cua %.2fg", data?.peakBrakeG ?: 0.0, data?.peakCornerG ?: 0.0)
            appendLine("Màn hình OXPRO: CPU $cpuStr | RAM $ramStr | GPS $gpsStr")
            appendLine("Đỉnh lực G (IMU): $peakG | Hướng: ${data?.headingVi?.ifBlank { "--" } ?: "--"}")
            if (prefs.lastParkedLat != 0.0 || prefs.lastParkedLon != 0.0) {
                val parkedAt = if (prefs.lastParkedTimeMs > 0L) {
                    SimpleDateFormat("HH:mm dd/MM", Locale.getDefault()).format(Date(prefs.lastParkedTimeMs))
                } else "--"
                appendLine(String.format(Locale.US, "Vị trí đỗ xe gần nhất (%s): %.5f, %.5f", parkedAt, prefs.lastParkedLat, prefs.lastParkedLon))
            }
        }.trim()
        val builder = AlertDialog.Builder(this)
            .setTitle("Báo cáo Khám xe cho Gara")
            .setMessage(report)
            .setPositiveButton("Đóng", null)
            .setNegativeButton("📡 Cảm biến OXPRO") { _, _ ->
                val diag = obdService?.buildOxproSensorReport() ?: "Chưa kết nối dịch vụ nền."
                AlertDialog.Builder(this)
                    .setTitle("Kiểm tra cảm biến màn hình OXPRO")
                    .setMessage(diag)
                    .setPositiveButton("Đóng", null)
                    .show()
            }
        if (prefs.lastParkedLat != 0.0 || prefs.lastParkedLon != 0.0) {
            builder.setNeutralButton("📍 Vị trí đỗ xe") { _, _ ->
                val lat = prefs.lastParkedLat
                val lon = prefs.lastParkedLon
                val uri = Uri.parse("geo:$lat,$lon?q=$lat,$lon(Vị trí đỗ xe Fadil)")
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
            }
        }
        builder.show()
    }

    private fun showFuelLedgerDialog() {
        val ledger = FuelLedgerRepository(this)
        AlertDialog.Builder(this)
            .setTitle("⛽ Sổ chi phí xăng & Tự hiệu chỉnh VE")
            .setMessage(ledger.formatLedgerReport(prefs))
            .setPositiveButton("Đóng", null)
            .setNeutralButton("⛽ Ghi đổ xăng mới") { _, _ -> showAddFuelFillUpDialog() }
            .show()
    }

    private fun showAddFuelFillUpDialog() {
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(40, 20, 40, 10)
        }
        val etLiters = EditText(this).apply {
            hint = "Số lít đã đổ (VD: 25.5)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        val etVnd = EditText(this).apply {
            hint = "Tổng tiền VNĐ (VD: 550000)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        val etOdo = EditText(this).apply {
            hint = "Số ODO hiện tại (km)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            if (prefs.totalOdoKm > 0f) setText(prefs.totalOdoKm.toInt().toString())
        }
        val etNote = EditText(this).apply {
            hint = "Ghi chú (VD: RON95-III Petrolimex)"
        }
        box.addView(etLiters)
        box.addView(etVnd)
        box.addView(etOdo)
        box.addView(etNote)

        AlertDialog.Builder(this)
            .setTitle("⛽ Ghi lần đổ xăng mới")
            .setView(box)
            .setPositiveButton("Lưu & Hiệu chỉnh VE") { _, _ ->
                val liters = etLiters.text.toString().replace(',', '.').toDoubleOrNull() ?: 0.0
                val vnd = etVnd.text.toString().replace(".", "").replace(",", "").toLongOrNull() ?: 0L
                val odo = etOdo.text.toString().replace(',', '.').toDoubleOrNull() ?: prefs.totalOdoKm.toDouble()
                if (liters <= 0.0 || vnd <= 0L) {
                    Toast.makeText(this, "Ông chủ vui lòng nhập số lít và số tiền hợp lệ", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val msg = FuelLedgerRepository(this).addFillUp(prefs, liters, vnd, odo, etNote.text.toString())
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                showFuelLedgerDialog()
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    companion object {
        const val EXTRA_USER_EXPLICIT_OPEN = "extra_user_explicit_open"
        private var handledSilentBootThisProcess = false
        private var handledSilentServiceStartThisProcess = false
        private var lastHandledAccWakeMs = 0L
    }
}
