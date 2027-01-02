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
import com.fadil.obdhud.assistant.OnlineQuickLookupEngine
import com.fadil.obdhud.assistant.LocalVoiceCommandRouter
import com.fadil.obdhud.data.DateReminderHelper
import com.fadil.obdhud.data.DriveMood
import com.fadil.obdhud.data.CarKnowledgeRepository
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
    private var lastTelemetry: TelemetryData? = null
    private var forceExpertModeInSession = false
    private var showingVehicleScanTab = false
    private var lastAutoAccPromptMs = 0L
    private var canbusSectionExpanded = true
    private var obdSectionExpanded = true
    private var lastCanbusScanExtra = ""
    private var lastObdScanExtra = "" 
    private var isBound = false
    private var collectJobs = mutableListOf<Job>()
    private var lastScannedDtcItems: List<DtcItem> = emptyList()
    private val offlineDtcRepo by lazy { DtcOfflineRepository(this) }
    private var lastDtcText: String = "Kho 308 mã lỗi & hướng dẫn xử lý offline (đa hãng: Fadil/GM, Toyota, Hyundai/Kia, Honda, Ford/Mazda, Mitsubishi...). Bấm 'Quét lỗi' khi cắm Vgate hoặc 'Tra mã' để tra cứu ngay."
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
        com.fadil.obdhud.data.SharedHttpClient.initCache(this)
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
        binding.gaugeOilCvt.configure("DẦU MÁY / CVT", "°C", 20f, 135f)
        binding.gaugeFuel.configure("MỨC XĂNG", "%", 0f, 100f)

        setupButtons()
        setupSimpleDashboardButtons()
        applyDashboardMode()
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
        applyDashboardMode()
        renderSimpleDashboard(lastTelemetry)
        checkAndPromptAccessibilityIfNeeded()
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


    private fun checkAndPromptAccessibilityIfNeeded() {
        if (!prefs.autoCheckAccessibilityEnabled) return
        if (com.fadil.obdhud.assistant.OxproSystemController.isAccessibilityEnabled(this)) return
        val now = System.currentTimeMillis()
        if (now - lastAutoAccPromptMs < 20_000L) return
        lastAutoAccPromptMs = now
        Toast.makeText(
            this,
            "⚠️ Quyền Trợ năng đang tắt — mở thẳng Cài đặt để bật lại Fadil HUD - DNT",
            Toast.LENGTH_LONG
        ).show()
        runCatching {
            startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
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

        binding.cardAlertStatus.setOnClickListener {
            showAlertHistoryDialog()
        }

        binding.btnScanDtc.setOnClickListener { runDtcScan() }
        binding.btnLookupDtc.setOnClickListener { showOfflineDtcLookupDialog() }
        binding.btnClearDtc.setOnClickListener { showClearDtcConfirmDialog() }
        fun renderDriveMoodButton() {
            binding.btnDriveMood.text = if (prefs.autoNightMoodEnabled) {
                "🤖 ${prefs.driveMood.shortLabel}"
            } else {
                prefs.driveMood.shortLabel
            }
        }
        renderDriveMoodButton()
        binding.btnDriveMood.setOnClickListener {
            val all = DriveMood.entries
            if (prefs.autoNightMoodEnabled) {
                prefs.autoNightMoodEnabled = false
                val next = all[(all.indexOf(prefs.driveMood) + 1) % all.size]
                prefs.applyDriveMood(next)
                renderDriveMoodButton()
                startService(Intent(this, ObdForegroundService::class.java).setAction(ObdForegroundService.ACTION_APPLY_MOOD))
                Toast.makeText(this, "Khóa thủ công: ${next.labelVi}", Toast.LENGTH_SHORT).show()
            } else if (prefs.driveMood == all.last()) {
                prefs.autoNightMoodEnabled = true
                startService(Intent(this, ObdForegroundService::class.java).setAction(ObdForegroundService.ACTION_APPLY_MOOD))
                renderDriveMoodButton()
                Toast.makeText(this, "Đã bật lại Tự động (ngày/đêm/đèo dốc)", Toast.LENGTH_SHORT).show()
            } else {
                val next = all[(all.indexOf(prefs.driveMood) + 1) % all.size]
                prefs.applyDriveMood(next)
                renderDriveMoodButton()
                startService(Intent(this, ObdForegroundService::class.java).setAction(ObdForegroundService.ACTION_APPLY_MOOD))
                Toast.makeText(this, "Khóa thủ công: ${next.labelVi}", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnTabBasic.setOnClickListener {
            if (showingVehicleScanTab) {
                showingVehicleScanTab = false
                applyDashboardMode()
            }
        }
        binding.btnTabVehicleScan.setOnClickListener {
            if (!showingVehicleScanTab) {
                showingVehicleScanTab = true
                applyDashboardMode()
            } else {
                renderVehicleScanPanel()
            }
        }
        binding.btnMainUnifiedScan.setOnClickListener {
            runMainUnifiedVehicleScan()
        }
        binding.llScanCanbusHeader.setOnClickListener {
            canbusSectionExpanded = !canbusSectionExpanded
            binding.llScanCanbusBody.visibility = if (canbusSectionExpanded) View.VISIBLE else View.GONE
            binding.tvScanCanbusArrow.text = if (canbusSectionExpanded) "▼" else "▶"
        }
        binding.llScanObdHeader.setOnClickListener {
            obdSectionExpanded = !obdSectionExpanded
            binding.llScanObdBody.visibility = if (obdSectionExpanded) View.VISIBLE else View.GONE
            binding.tvScanObdArrow.text = if (obdSectionExpanded) "▼" else "▶"
        }
        binding.btnOpenCopilot.setOnClickListener {
            startActivity(Intent(this, GeminiWebViewActivity::class.java))
        }
        binding.btnFeatureLab.setOnClickListener { startActivity(Intent(this, FeatureLabActivity::class.java)) }
        binding.btnSettings.setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        setupExpertTileHelpClicks()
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
        if (prefs.alwaysOnVoiceEnabled || (prefs.edgeLedEnabled && prefs.usesAnyMusicAudio())) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.RECORD_AUDIO)
            }
        }
        if (checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.READ_PHONE_STATE)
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
        lastTelemetry = data
                    if (showingVehicleScanTab) renderVehicleScanPanel()
        renderSimpleDashboard(data)
        val ect = data.coolantTempC
        val ectColor = when {
            ect == null -> 0xFF38BDF8.toInt()
            ect >= prefs.ectDangerTempC -> 0xFFEF4444.toInt()
            ect >= prefs.ectWarnTempC -> 0xFFF59E0B.toInt()
            else -> 0xFF38BDF8.toInt()
        }
        binding.gaugeEct.setValue(ect?.toFloat(), ect?.toString() ?: "--", ectColor)

        val volt = data.voltageV
        val effAccMin = minOf(prefs.voltAccMin.toDouble(), 11.2)
        val effRunMin = minOf(prefs.voltRunningMin.toDouble(), 12.2)
        val voltColor = when {
            volt == null -> 0xFF4ADE80.toInt()
            volt > prefs.voltRunningMax || volt < effAccMin -> 0xFFEF4444.toInt()
            (data.rpm ?: 0) > 350 && volt < effRunMin -> 0xFFF59E0B.toInt()
            else -> 0xFF4ADE80.toInt()
        }
        binding.gaugeVolt.setValue(
            volt?.toFloat(),
            volt?.let { String.format(Locale.US, "%.1f", it) } ?: "--",
            voltColor
        )

        // Đồng hồ 3: Dầu hộp số CVT (ưu tiên khi đang nổ máy) hoặc Dầu máy ECU (22005C)
        val isTempCustomGauge = data.customPidUnit.contains("°C", ignoreCase = true) || data.customPidUnit.equals("C", ignoreCase = true)
        val cvtGaugeVal = data.customPidValue?.takeUnless { isTempCustomGauge && (it <= -39.5 || ((data.rpm ?: 0) <= 50 && it <= -35.0)) }
        val oilGaugeVal = data.oilTempC
        val primaryOilTemp = when {
            cvtGaugeVal != null && oilGaugeVal != null -> maxOf(cvtGaugeVal, oilGaugeVal)
            cvtGaugeVal != null -> cvtGaugeVal
            else -> oilGaugeVal
        }
        val oilGaugeColor = when {
            primaryOilTemp == null -> 0xFF38BDF8.toInt()
            primaryOilTemp >= 120.0 -> 0xFFEF4444.toInt()
            primaryOilTemp >= 105.0 -> 0xFFF59E0B.toInt()
            else -> 0xFF38BDF8.toInt()
        }
        val oilGaugeTitle = when {
            cvtGaugeVal != null && (oilGaugeVal == null || cvtGaugeVal >= oilGaugeVal) -> "DẦU HỘP SỐ CVT"
            oilGaugeVal != null -> "DẦU MÁY ECU"
            else -> "DẦU MÁY / CVT"
        }
        binding.gaugeOilCvt.setLabels(oilGaugeTitle, "°C")
        binding.gaugeOilCvt.setValue(
            primaryOilTemp?.toFloat(),
            primaryOilTemp?.let { String.format(Locale.US, "%.0f", it) } ?: "--",
            oilGaugeColor
        )

        // Đồng hồ 4: Mức xăng (%) kèm luôn dự báo số km còn đi được (~XXX km)
        val fuelGaugePct = data.fuelLevelPct
        val liveDistForGauge = ObdForegroundService.activeInstance?.tripStats?.value?.distanceKm ?: 0.0
        val avgL100ForGauge = if (liveDistForGauge >= 0.3 && data.tripFuelLiters > 0.01) {
            ((data.tripFuelLiters / liveDistForGauge) * 100.0).coerceIn(4.5, 14.0)
        } else 6.8
        val estKmGauge = fuelGaugePct?.let {
            ((it / 100.0) * 32.0 / avgL100ForGauge * 100.0).toInt().coerceAtLeast(0)
        }
        val fuelGaugeColor = when {
            fuelGaugePct == null -> 0xFF4ADE80.toInt()
            fuelGaugePct <= 15 -> 0xFFEF4444.toInt()
            fuelGaugePct <= 25 -> 0xFFF59E0B.toInt()
            else -> 0xFF4ADE80.toInt()
        }
        binding.gaugeFuel.setLabels(
            title = "MỨC XĂNG",
            unit = estKmGauge?.let { "~$it km" } ?: "-- km"
        )
        binding.gaugeFuel.setValue(
            fuelGaugePct?.toFloat(),
            fuelGaugePct?.let { "$it%" } ?: "--",
            fuelGaugeColor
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

        val isTempCustom = data.customPidUnit.contains("°C", ignoreCase = true) || data.customPidUnit.equals("C", ignoreCase = true)
        val safeCustom = data.customPidValue?.takeUnless { isTempCustom && (it <= -39.5 || ((data.rpm ?: 0) <= 50 && it <= -35.0)) }
        val cvtTxt = safeCustom?.let { String.format(Locale.US, "CVT %.0f%s", it, data.customPidUnit) } ?: "CVT --"
        val oilTxt = data.oilTempC?.let { String.format(Locale.US, "Dầu %.0f°C", it) } ?: "Dầu --"
        binding.tvCustomVal.text = "$cvtTxt • $oilTxt"

        val acTxt = data.acPressureKpa?.let { String.format(Locale.US, "%.0f kPa", it) } ?: "-- kPa"
        val fanTxt = data.coolingFanPct?.let { String.format(Locale.US, "Quạt %.0f%%", it) } ?: "Quạt --"
        binding.tvAcFanVal.text = "$acTxt • $fanTxt"

        val catTxt = data.catalystTempC?.let { String.format(Locale.US, "%.0f°C", it) } ?: "--°C"
        val mafTxt = data.mafGramsPerSec?.let { String.format(Locale.US, "%.1f g/s", it) } ?: "-- g/s"
        binding.tvCatMafVal.text = "$catTxt • $mafTxt"

        val timTxt = data.timingAdvanceDeg?.let { String.format(Locale.US, "%+.0f°", it) } ?: "--°"
        val o1Txt = data.o2B1S1Volts?.let { String.format(Locale.US, "%.2f", it) } ?: "--"
        val o2Txt = data.o2B1S2Volts?.let { String.format(Locale.US, "%.2f", it) } ?: "--"
        binding.tvTimingO2Val.text = "$timTxt • $o1Txt/$o2Txt V"

        val mfNow = data.misfireCylTotal?.toString() ?: "--"
        val mfHist = data.misfireHistoryTotal?.toString() ?: "--"
        binding.tvMisfireVal.text = "Nay: $mfNow • LS: $mfHist"

        val kmClr = data.distSinceClearKm?.let { "$it km" } ?: "-- km"
        val wuClr = data.warmupsSinceClear?.let { "$it lần" } ?: "-- lần"
        binding.tvSinceClearVal.text = "$kmClr • $wuClr"

        val evapTxt = data.evapPurgePct?.let { String.format(Locale.US, "%.0f%%", it) } ?: "--%"
        val knTxt = data.knockVolts?.let { String.format(Locale.US, "%.2fV", it) } ?: "--V"
        binding.tvEvapKnockVal.text = "$evapTxt • $knTxt"

        val alertColor = when (data.alertLevel) {
            AlertLevel.DANGER -> 0xFFB91C1C.toInt()
            AlertLevel.WARNING -> 0xFFB45309.toInt()
            AlertLevel.NORMAL -> 0xFF162033.toInt()
        }
        val liveDistKm = ObdForegroundService.activeInstance?.tripStats?.value?.distanceKm ?: 0.0
        val tripAvgL100 = if (liveDistKm >= 0.3 && data.tripFuelLiters > 0.01) {
            ((data.tripFuelLiters / liveDistKm) * 100.0).coerceIn(2.0, 25.0)
        } else null
        if (prefs.fuelEcoEnabled) {
            val instTxt = data.instantFuelLPer100Km?.let {
                String.format(Locale.US, "%.1f", it)
            } ?: data.instantFuelLPerHour?.let {
                String.format(Locale.US, "%.1fL/h", it)
            } ?: "--"
            val avgTxt = tripAvgL100?.let { String.format(Locale.US, "TB %.1f", it) } ?: "TB --"
            binding.tvFuelInstantVal.text = "$instTxt • $avgTxt L/100"
            val costK = data.tripFuelCostVnd / 1000L
            val costStr = if (costK >= 1L) "${costK}k đ" else "${data.tripFuelCostVnd}đ"
            binding.tvFuelEcoVal.text = String.format(Locale.US, "%.2fL (%s) • Eco %d", data.tripFuelLiters, costStr, data.ecoScore)
        } else {
            binding.tvFuelInstantVal.text = "Đã tắt"
            binding.tvFuelEcoVal.text = "Đã tắt"
        }

        val fuelPctNow = data.fuelLevelPct
        binding.tvFuelRangeVal.text = if (fuelPctNow != null) {
            val avgUse = tripAvgL100 ?: 6.8
            val estKm = ((fuelPctNow / 100.0) * 32.0 / avgUse * 100.0).toInt().coerceAtLeast(0)
            "$fuelPctNow% • ~$estKm km"
        } else {
            "--% • ~-- km"
        }

        if (prefs.altitudeSlopeEnabled) {
            val altStr = data.altitudeM?.let { "${it}m" } ?: "--m"
            val slpStr = data.slopePct?.let { String.format(Locale.US, "%+.0f%%", it) } ?: "--%"
            val baroStr = data.baroKpa?.let { " • ${it}kPa" } ?: ""
            binding.tvAltSlopeVal.text = "$altStr $slpStr$baroStr"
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
        val persisted = obdService?.getAlertHistory() ?: stats.alertLog
        val logsPart = if (persisted.isEmpty()) {
            "Chưa có cảnh báo / lỗi nào được ghi nhận."
        } else {
            "=== NHẬT KÝ BÁO LỖI LÂU DÀI (${persisted.size} mục mới nhất) ===\n" + persisted.joinToString("\n")
        }
        val csvPart = obdService?.getCsvLogsInfo() ?: ""
        binding.tvDtcOutput.text = "$logsPart\n\n=== NHẬT KÝ CSV ===\n$csvPart"
    }

    private fun showAlertHistoryDialog() {
        val persisted = obdService?.getAlertHistory()
            ?: obdService?.tripStats?.value?.alertLog
            ?: emptyList()
        val body = if (persisted.isEmpty()) {
            "Chưa có cảnh báo hay báo lỗi giọng nói nào được ghi nhận.\n\nMọi cảnh báo giọng nói & lỗi OBD2 sẽ tự động lưu lâu dài tại đây (tối đa 150 mục, giữ nguyên qua các lần tắt/mở máy)."
        } else {
            persisted.joinToString("\n\n")
        }
        val tv = android.widget.TextView(this).apply {
            text = body
            textSize = 15f
            setTextColor(0xFFE2E8F0.toInt())
            setPadding(28, 20, 28, 20)
            setTextIsSelectable(true)
        }
        val sv = android.widget.ScrollView(this).apply { addView(tv) }
        AlertDialog.Builder(this)
            .setTitle("📋 Nhật ký báo lỗi & cảnh báo (${persisted.size})")
            .setView(sv)
            .setPositiveButton("Đóng", null)
            .setNeutralButton("Xóa nhật ký") { _, _ ->
                obdService?.clearAlertHistory()
                if (showingAlertLogTab) renderAlertLog(obdService?.tripStats?.value ?: TripStats())
                Toast.makeText(this, "Đã xóa nhật ký báo lỗi", Toast.LENGTH_SHORT).show()
            }
            .show()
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
                val uri = Uri.parse("geo:$lat,$lon?z=16&q=$lat,$lon(Vị trí đỗ xe Fadil)")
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

    private fun applyDashboardMode() {
        if (showingVehicleScanTab) {
            binding.svVehicleScanPanel.visibility = View.VISIBLE
            binding.svSimpleDashboard.visibility = View.GONE
            binding.llExpertCockpitContainer.visibility = View.GONE
            binding.btnSwitchToSimple.visibility = View.GONE
            binding.btnTabBasic.backgroundTintList = android.content.res.ColorStateList.valueOf(0xFF1E293B.toInt())
            binding.btnTabBasic.setTextColor(0xFFCBD5E1.toInt())
            binding.btnTabVehicleScan.text = "📊 Thông số"
            binding.btnTabVehicleScan.backgroundTintList = android.content.res.ColorStateList.valueOf(0xFF0284C7.toInt())
            binding.btnTabVehicleScan.setTextColor(0xFFFFFFFF.toInt())
            renderVehicleScanPanel()
            return
        }
        binding.svVehicleScanPanel.visibility = View.GONE
        binding.btnTabBasic.backgroundTintList = android.content.res.ColorStateList.valueOf(0xFF0284C7.toInt())
        binding.btnTabBasic.setTextColor(0xFFFFFFFF.toInt())
        binding.btnTabVehicleScan.text = "📊 Thông số"
        binding.btnTabVehicleScan.backgroundTintList = android.content.res.ColorStateList.valueOf(0xFF1E293B.toInt())
        binding.btnTabVehicleScan.setTextColor(0xFFCBD5E1.toInt())
        val showSimple = prefs.simpleBeginnerModeEnabled && !forceExpertModeInSession
        binding.svSimpleDashboard.visibility = if (showSimple) View.VISIBLE else View.GONE
        binding.llExpertCockpitContainer.visibility = if (showSimple) View.GONE else View.VISIBLE
        binding.btnSwitchToSimple.visibility = if (!showSimple && prefs.simpleBeginnerModeEnabled) View.VISIBLE else View.GONE
        if (showSimple) {
            renderSimpleDashboard(lastTelemetry)
        }
    }

    private fun resolveObdDongleName(): String {
        return when (prefs.connectionMode) {
            com.fadil.obdhud.data.ConnectionMode.BLUETOOTH_SPP -> {
                val nm = prefs.btDeviceName.trim()
                if (nm.isNotEmpty()) "$nm (BT SPP)" else "Chưa chọn cục Bluetooth"
            }
            com.fadil.obdhud.data.ConnectionMode.BLUETOOTH_BLE -> {
                val nm = prefs.btDeviceName.trim()
                if (nm.isNotEmpty()) "$nm (BLE 4.0)" else "Chưa chọn cục BLE"
            }
            com.fadil.obdhud.data.ConnectionMode.WIFI_TCP -> "Wi-Fi (${prefs.wifiHost}:${prefs.wifiPort})"
            com.fadil.obdhud.data.ConnectionMode.USB_SERIAL -> "USB OTG (ELM327)"
        }
    }

    private fun populateHorizontalMetricGrid(
        container: android.widget.LinearLayout,
        items: List<Triple<String, String, Int>>,
        columns: Int = 4
    ) {
        container.removeAllViews()
        val dp = resources.displayMetrics.density
        val padH = (9 * dp).toInt()
        val padV = (7 * dp).toInt()
        val gap = (5 * dp).toInt()
        var idx = 0
        while (idx < items.size) {
            val row = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = gap
                }
            }
            for (c in 0 until columns) {
                val cell = android.widget.LinearLayout(this).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    layoutParams = android.widget.LinearLayout.LayoutParams(
                        0,
                        android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                        1f
                    ).apply {
                        if (c < columns - 1) marginEnd = gap
                    }
                    setPadding(padH, padV, padH, padV)
                }
                if (idx < items.size) {
                    val (label, value, colorInt) = items[idx]
                    cell.setBackgroundColor(0xFF0B1324.toInt())
                    val tvLabel = android.widget.TextView(this).apply {
                        text = label
                        setTextColor(0xFF94A3B8.toInt())
                        textSize = 12.5f
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    }
                    val tvVal = android.widget.TextView(this).apply {
                        text = value
                        setTextColor(colorInt)
                        textSize = 15.5f
                        setTypeface(null, android.graphics.Typeface.BOLD)
                        maxLines = 2
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    }
                    cell.addView(tvLabel)
                    cell.addView(tvVal)
                }
                row.addView(cell)
                idx++
            }
            container.addView(row)
        }
    }

    private fun renderVehicleScanPanel() {
        val cOk = 0xFF4ADE80.toInt()
        val cCyan = 0xFF38BDF8.toInt()
        val cWarn = 0xFFFBBF24.toInt()
        val cWhite = 0xFFF1F5F9.toInt()
        val cMuted = 0xFF94A3B8.toInt()

        // ============================================================
        // 1. BÊN TRÊN: CANBUS TỪ MÀN HÌNH (FULL WIDTH, THU GỌN ĐƯỢC)
        // ============================================================
        val bridge = com.fadil.obdhud.obd.FytSyuCanbusBridge
        val canOk = bridge.isConnected
        val boxRaw = bridge.liveCanBoxId
        val boxStr = if (boxRaw != null) "Box #${boxRaw and 0xFFFF} / Car #${(boxRaw ushr 16) and 0xFFFF}" else "--"
        binding.tvScanCanbusHeader.text = if (boxRaw != null) {
            "📺 CANBUS TỪ MÀN HÌNH • $boxStr"
        } else {
            "📺 CANBUS TỪ MÀN HÌNH (OXPRO / FYT)"
        }
        binding.tvScanCanbusStatus.text = if (canOk) "✅ Đang nhận trực tiếp" else "○ Chưa có tín hiệu"
        binding.tvScanCanbusStatus.setTextColor(if (canOk) cOk else cMuted)
        binding.llScanCanbusBody.visibility = if (canbusSectionExpanded) View.VISIBLE else View.GONE
        binding.tvScanCanbusArrow.text = if (canbusSectionExpanded) "▼" else "▶"

        val (canCounts, canRawDump) = bridge.buildCompactLiveSnapshot()
        val hl = bridge.liveHeadlightsOn
        val rev = bridge.liveReverseState
        val steerDeg = bridge.liveCanbusSteeringDeg
        val frontDoors = if (bridge.hasDoorUpdate) {
            "${if (bridge.doorFlOpen) "MỞ" else "Đóng"} / ${if (bridge.doorFrOpen) "MỞ" else "Đóng"}"
        } else "Đóng / Đóng"
        val rearDoors = if (bridge.hasDoorUpdate) {
            "${if (bridge.doorRlOpen) "MỞ" else "Đóng"} / ${if (bridge.doorRrOpen) "MỞ" else "Đóng"}"
        } else "Đóng / Đóng"
        val hoodTrunk = if (bridge.hasDoorUpdate) {
            "${if (bridge.doorEngineOpen) "MỞ" else "Đóng"} / ${if (bridge.doorTrunkOpen) "MỞ" else "Đóng"}"
        } else "Đóng / Đóng"
        val canVolt = bridge.liveCanbusBatteryVolt
        val canEct = bridge.liveCanbusCoolantC
        val canPct201 = bridge.liveCanbusAmbientTempC
        val mcuVol = bridge.liveMcuVolume?.let { if (bridge.liveMcuMuted) "$it (Tắt tiếng)" else "$it" } ?: "--"
        val mcuBright = bridge.liveMcuBrightness?.let { "$it%" } ?: "--"
        val mcuApp = bridge.liveMcuAppId?.let { "App #$it" } ?: "--"

        val canItems = listOf(
            Triple("Kết nối Canbus", if (canOk) "Đang hoạt động" else "Chưa kết nối", if (canOk) cOk else cMuted),
            Triple("Hộp CanBox / Xe", boxStr, if (boxRaw != null) cCyan else cMuted),
            Triple("Đèn pha / ILL", when (hl) { true -> "Đang BẬT"; false -> "Đang TẮT"; else -> "--" }, if (hl == true) cWarn else cWhite),
            Triple("Số lùi (Reverse)", when (rev) { true -> "Đang vào lùi"; false -> "Bình thường"; else -> "--" }, if (rev == true) cWarn else cWhite),
            Triple("Góc lái vô-lăng", steerDeg?.let { "$it°" } ?: "--", if (steerDeg != null) cCyan else cMuted),
            Triple("Cửa trước (Trái/Phải)", frontDoors, if (bridge.doorFlOpen || bridge.doorFrOpen) cWarn else cOk),
            Triple("Cửa sau (Trái/Phải)", rearDoors, if (bridge.doorRlOpen || bridge.doorRrOpen) cWarn else cOk),
            Triple("Capo / Cốp sau", hoodTrunk, if (bridge.doorEngineOpen || bridge.doorTrunkOpen) cWarn else cOk),
            Triple("Ắc quy Canbus", canVolt?.let { String.format(java.util.Locale.US, "%.1f V", it) } ?: "--", if (canVolt != null) cOk else cMuted),
            Triple("Nước mát Canbus", canEct?.let { "$it °C" } ?: "--", if (canEct != null) cCyan else cMuted),
            Triple("Thông số CAN[201]", canPct201?.let { "$it%" } ?: "--", if (canPct201 != null) cWhite else cMuted),
            Triple("Âm lượng MCU", mcuVol, cWhite),
            Triple("Độ sáng màn hình", mcuBright, cWhite),
            Triple("Nguồn Media MCU", mcuApp, cWhite),
            Triple("Kênh mã đang nhận", canCounts, cCyan),
            Triple("Ghi chú cầu nối", bridge.connectionNote.ifBlank { "--" }, cMuted)
        )
        populateHorizontalMetricGrid(binding.llScanCanbusGrid, canItems, columns = 4)

        val canDetailParts = listOfNotNull(
            canRawDump.takeIf { it.isNotBlank() }?.let { "▸ Dữ liệu mã Canbus đang sống:\n$it" },
            lastCanbusScanExtra.takeIf { it.isNotBlank() }
        )
        if (canDetailParts.isNotEmpty()) {
            binding.tvScanCanbusRawDetails.visibility = View.VISIBLE
            binding.tvScanCanbusRawDetails.text = canDetailParts.joinToString("\n\n")
        } else {
            binding.tvScanCanbusRawDetails.visibility = View.GONE
        }

        // ============================================================
        // 2. BÊN DƯỚI: OBD2 — CỤC KẾT NỐI (FULL WIDTH, THU GỌN ĐƯỢC)
        // ============================================================
        val dongle = resolveObdDongleName()
        val connState = obdService?.connectionState?.value ?: ConnectionState.DISCONNECTED
        val d = lastTelemetry
        val obdOk = connState == ConnectionState.CONNECTED && d?.isOxproStandalone != true

        binding.tvScanObdHeader.text = "🔌 OBD2 — $dongle"
        binding.tvScanObdStatus.text = when {
            obdOk -> "✅ Đang kết nối trực tiếp"
            connState == ConnectionState.CONNECTING || connState == ConnectionState.INITIALIZING || connState == ConnectionState.RECONNECTING ->
                "⏳ ${connState.labelVi}"
            else -> "○ Chưa kết nối"
        }
        binding.tvScanObdStatus.setTextColor(if (obdOk) cOk else cWarn)
        binding.llScanObdBody.visibility = if (obdSectionExpanded) View.VISIBLE else View.GONE
        binding.tvScanObdArrow.text = if (obdSectionExpanded) "▼" else "▶"

        val voltSrc = d?.voltageSource?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""
        val instFuelStr = when {
            d?.instantFuelLPer100Km != null -> String.format(java.util.Locale.US, "%.1f L/100km", d.instantFuelLPer100Km)
            d?.instantFuelLPerHour != null -> String.format(java.util.Locale.US, "%.2f L/h", d.instantFuelLPerHour)
            else -> "--"
        }
        val stftStr = d?.stftPct?.let { String.format(java.util.Locale.US, "%+.1f%%", it) } ?: "--"
        val ltftStr = d?.ltftPct?.let { String.format(java.util.Locale.US, "%+.1f%%", it) } ?: "--"
        val o2s1 = d?.o2B1S1Volts?.let { String.format(java.util.Locale.US, "%.2fV", it) } ?: "--"
        val o2s2 = d?.o2B1S2Volts?.let { String.format(java.util.Locale.US, "%.2fV", it) } ?: "--"
        val altStr = d?.altitudeM?.let { "${it}m" } ?: "--"
        val slopeStr = d?.slopePct?.let { String.format(java.util.Locale.US, "%+.1f%%", it) } ?: "--"
        val tripFuelStr = if (d != null && d.tripFuelLiters > 0.0) {
            String.format(java.util.Locale.US, "%.2f L • %,dđ", d.tripFuelLiters, d.tripFuelCostVnd)
        } else "--"
        val customOrIdleLabel = if (!d?.customPidLabel.isNullOrBlank()) d!!.customPidLabel else "Chờ nổ tại chỗ"
        val customOrIdleVal = if (!d?.customPidLabel.isNullOrBlank() && d?.customPidValue != null) {
            String.format(java.util.Locale.US, "%.1f %s", d.customPidValue, d.customPidUnit).trim()
        } else if (d != null && d.idlingDurationSec > 0L) {
            "${d.idlingDurationSec / 60}p ${d.idlingDurationSec % 60}s"
        } else "--"

        val obdItems = listOf(
            // Hàng 1: Vận hành
            Triple("Tốc độ (OBD2)", d?.speedKmh?.let { "$it km/h" } ?: "--", cWhite),
            Triple("Vòng tua (RPM)", d?.rpm?.let { "$it RPM" } ?: "--", cWhite),
            Triple("Tải động cơ", d?.engineLoadPct?.let { "${it.toInt()}%" } ?: "--", cCyan),
            Triple("Bướm ga (TPS)", d?.throttlePct?.let { "${it.toInt()}%" } ?: "--", cCyan),
            // Hàng 2: Nhiệt độ & Giải nhiệt
            Triple("Nước làm mát (ECT)", d?.coolantTempC?.let { "$it °C" } ?: "--", if ((d?.coolantTempC ?: 0) >= 102) cWarn else cOk),
            Triple("Tốc độ tăng nhiệt", if (d != null) String.format(java.util.Locale.US, "%+.1f °C/phút", d.ectRiseRatePerMin) else "--", cWhite),
            Triple("Dầu hộp số CVT", d?.oilTempC?.let { "${it.toInt()} °C" } ?: "--", cWarn),
            Triple("Quạt két nước", d?.coolingFanPct?.let { "${it.toInt()}%" } ?: "--", cCyan),
            // Hàng 3: Điện & Nhiên liệu
            Triple("Ắc quy OBD2", d?.voltageV?.let { String.format(java.util.Locale.US, "%.1f V%s", it, voltSrc) } ?: "--", cOk),
            Triple("Áp đề nổ Min", d?.crankingMinVoltV?.let { String.format(java.util.Locale.US, "%.2f V", it) } ?: "--", cWhite),
            Triple("Mức xăng", d?.fuelLevelPct?.let { "$it%" } ?: "--", cCyan),
            Triple("Xăng tức thời", instFuelStr, cCyan),
            // Hàng 4: Khí nạp & Hòa khí
            Triple("Khí nạp (IAT)", d?.intakeTempC?.let { "$it °C" } ?: "--", cWhite),
            Triple("Cổ hút (MAP)", d?.mapKpa?.let { "$it kPa" } ?: "--", cWhite),
            Triple("Lưu lượng gió (MAF)", d?.mafGramsPerSec?.let { String.format(java.util.Locale.US, "%.2f g/s", it) } ?: "--", cWhite),
            Triple("Hòa khí STFT / LTFT", "$stftStr / $ltftStr", cWhite),
            // Hàng 5: Đánh lửa & Khí xả
            Triple("Góc đánh lửa", d?.timingAdvanceDeg?.let { String.format(java.util.Locale.US, "%.1f°", it) } ?: "--", cWhite),
            Triple("Cảm biến Oxy S1/S2", "$o2s1 / $o2s2", cWhite),
            Triple("Bầu xúc tác (Cat)", d?.catalystTempC?.let { "${it.toInt()} °C" } ?: "--", cWarn),
            Triple("Áp suất gas A/C", d?.acPressureKpa?.let { "${it.toInt()} kPa" } ?: "--", cCyan),
            // Hàng 6: Chẩn đoán động cơ
            Triple("Bỏ máy hiện tại", d?.misfireCylTotal?.let { "$it lần" } ?: "--", if ((d?.misfireCylTotal ?: 0) > 0) cWarn else cOk),
            Triple("Lịch sử bỏ máy", d?.misfireHistoryTotal?.let { "$it lần" } ?: "--", cWhite),
            Triple("Kích nổ (Knock)", d?.knockVolts?.let { String.format(java.util.Locale.US, "%.2f V", it) } ?: "--", cWhite),
            Triple("Van hồi hơi EVAP", d?.evapPurgePct?.let { "${it.toInt()}%" } ?: "--", cWhite),
            // Hàng 7: Môi trường & Sau xóa lỗi
            Triple("Áp suất Baro", d?.baroKpa?.let { "$it kPa" } ?: "--", cWhite),
            Triple("Độ cao / Độ dốc", "$altStr / $slopeStr", cWhite),
            Triple("Km sau xóa lỗi", d?.distSinceClearKm?.let { "$it km" } ?: "--", cWhite),
            Triple("Nổ máy sau xóa", d?.warmupsSinceClear?.let { "$it lần" } ?: "--", cWhite),
            // Hàng 8: Sức khỏe & Hành trình
            Triple("Điểm sức khỏe xe", d?.let { "${it.vehicleHealthScore}%" } ?: "--", cOk),
            Triple("Điểm lái Eco", d?.let { "${it.ecoScore} đ" } ?: "--", cOk),
            Triple("Tiêu thụ chuyến", tripFuelStr, cCyan),
            Triple(customOrIdleLabel, customOrIdleVal, cWhite)
        )
        populateHorizontalMetricGrid(binding.llScanObdGrid, obdItems, columns = 4)

        val obdDetailParts = mutableListOf<String>()
        d?.vehicleHealthSummary?.takeIf { it.isNotBlank() }?.let {
            obdDetailParts.add("▸ Đánh giá tổng quan: $it")
        }
        if (lastObdScanExtra.isNotBlank()) {
            obdDetailParts.add(lastObdScanExtra)
        } else {
            val savedMatrix = prefs.obdCapabilityMatrix.trim()
            if (savedMatrix.isNotEmpty()) {
                obdDetailParts.add("▸ Danh mục PID đã lưu ($dongle):\n$savedMatrix")
            }
        }
        if (obdDetailParts.isNotEmpty()) {
            binding.tvScanObdRawDetails.visibility = View.VISIBLE
            binding.tvScanObdRawDetails.text = obdDetailParts.joinToString("\n\n")
        } else {
            binding.tvScanObdRawDetails.visibility = View.GONE
        }
    }

    private fun runMainUnifiedVehicleScan() {
        binding.btnMainUnifiedScan.isEnabled = false
        binding.btnMainUnifiedScan.text = "⏳ Đang quét..."
        binding.tvMainScanNotice.text = "⏳ Đang quét chi tiết Canbus màn hình và cục OBD2 (${resolveObdDongleName()})..."
        binding.tvMainScanNotice.setTextColor(0xFFFBBF24.toInt())

        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            // 1. Quét Canbus từ màn hình
            runCatching { com.fadil.obdhud.obd.FytSyuCanbusBridge.connect(applicationContext) }
            val canServices = runCatching {
                com.fadil.obdhud.obd.FytSyuCanbusBridge.scanHeadUnitCanbusServices(applicationContext)
            }.getOrDefault("")
            if (canServices.isNotBlank()) {
                lastCanbusScanExtra = "▸ Dịch vụ Canbus trên màn hình:\n$canServices"
            }

            // 2. Quét OBD2 (kết nối nếu đang ngắt, hoặc quét sâu ECU + PID Mode 01 nếu đã kết nối)
            val svc = obdService ?: ObdForegroundService.activeInstance
            var ecuSummary = ""
            var pidSummary = ""
            if (svc != null) {
                if (svc.connectionState.value == ConnectionState.DISCONNECTED && prefs.btDeviceAddress.isNotBlank()) {
                    runCatching { svc.startConnection() }
                    kotlinx.coroutines.delay(1_200L)
                }
                val isObdLive = svc.connectionState.value == ConnectionState.CONNECTED && lastTelemetry?.isOxproStandalone != true
                if (isObdLive) {
                    svc.setScanPaused(true)
                    try {
                        val ecus = runCatching {
                            svc.probeActiveEcuModules { progress ->
                                runOnUiThread { binding.tvMainScanNotice.text = progress }
                            }
                        }.getOrDefault(emptyList())
                        if (ecus.isNotEmpty()) {
                            val alive = ecus.filter { it.second }
                            ecuSummary = "▸ Hộp ECU phản hồi (${alive.size}/${ecus.size}): " +
                                if (alive.isNotEmpty()) {
                                    alive.joinToString("  •  ") { "${it.first.header} (${it.first.label})" }
                                } else {
                                    "Chỉ nhận kênh chuẩn 7DF"
                                }
                        }
                        val pids = runCatching {
                            svc.scanSupportedMode01Pids { progress ->
                                runOnUiThread { binding.tvMainScanNotice.text = progress }
                            }
                        }.getOrDefault(emptyList())
                        if (pids.isNotEmpty()) {
                            pidSummary = "▸ Danh mục PID Mode 01 hỗ trợ (${pids.size} mã):\n" +
                                pids.joinToString("  |  ") { (code, name) ->
                                    String.format(java.util.Locale.US, "01%02X: %s", code, name)
                                }
                        }
                    } finally {
                        svc.setScanPaused(false)
                    }
                } else {
                    kotlinx.coroutines.delay(600L)
                }
            }
            val combinedObd = listOf(ecuSummary, pidSummary).filter { it.isNotBlank() }.joinToString("\n\n")
            if (combinedObd.isNotBlank()) {
                lastObdScanExtra = combinedObd
            }

            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                canbusSectionExpanded = true
                obdSectionExpanded = true
                renderVehicleScanPanel()
                val timeStr = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
                val canState = if (com.fadil.obdhud.obd.FytSyuCanbusBridge.isConnected) "Canbus màn hình: OK" else "Canbus màn hình: Chưa có"
                val obdState = if ((obdService?.connectionState?.value == ConnectionState.CONNECTED) && lastTelemetry?.isOxproStandalone != true) {
                    "OBD2 (${resolveObdDongleName()}): OK"
                } else {
                    "OBD2 (${resolveObdDongleName()}): Chưa kết nối"
                }
                binding.tvMainScanNotice.text = "✅ Quét xong lúc $timeStr • $canState  |  $obdState"
                binding.tvMainScanNotice.setTextColor(0xFF4ADE80.toInt())
                binding.btnMainUnifiedScan.isEnabled = true
                binding.btnMainUnifiedScan.text = "🔍 Quét tất cả (Canbus + OBD2)"
            }
        }
    }

    private fun setupSimpleDashboardButtons() {
        binding.btnSwitchToExpert.setOnClickListener {
            forceExpertModeInSession = true
            applyDashboardMode()
        }
        binding.btnSwitchToSimple.setOnClickListener {
            forceExpertModeInSession = false
            applyDashboardMode()
        }
        binding.btnSimpleReconnect.setOnClickListener {
            val svc = obdService ?: run { startAndBindObdService(); return@setOnClickListener }
            if (svc.connectionState.value == ConnectionState.DISCONNECTED || svc.connectionState.value == ConnectionState.ERROR) {
                svc.startConnection()
                Toast.makeText(this, "Đang kết nối lại cổng OBD2...", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Cổng OBD2 đang hoạt động bình thường", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnSimpleFixVolume.setOnClickListener {
            runCatching {
                com.fadil.obdhud.assistant.OxproSystemController.setMediaVolumePercent(this, 60)
            }.onFailure {
                val am = getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                if (am != null) {
                    val maxV = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                    val target = kotlin.math.round(maxV * 0.6f).toInt().coerceIn(1, maxV)
                    runCatching { am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, target, 0) }
                }
            }
            binding.btnSimpleFixVolume.visibility = View.GONE
            runCatching {
                startService(
                    Intent(this, ObdForegroundService::class.java)
                        .setAction(ObdForegroundService.ACTION_SPEAK_TEXT)
                        .putExtra(ObdForegroundService.EXTRA_SPEAK_TEXT, "Đã bật lại âm lượng 60 phần trăm rồi nhé!")
                )
            }
        }
        binding.btnSimplePreTrip.setOnClickListener {
            val summary = LocalVoiceCommandRouter.buildPreTripCheckSummary(this, lastTelemetry)
            runCatching {
                startService(
                    Intent(this, ObdForegroundService::class.java)
                        .setAction(ObdForegroundService.ACTION_SPEAK_TEXT)
                        .putExtra(ObdForegroundService.EXTRA_SPEAK_TEXT, summary)
                )
            }
            AlertDialog.Builder(this)
                .setTitle("🩺 Kiểm tra xe trước khi đi xa")
                .setMessage(summary)
                .setPositiveButton("Đã hiểu", null)
                .setNeutralButton("🔊 Thử loa 2 giây") { _, _ ->
                    runCatching {
                        startService(
                            Intent(this, ObdForegroundService::class.java)
                                .setAction(ObdForegroundService.ACTION_SPEAK_TEXT)
                                .putExtra(ObdForegroundService.EXTRA_SPEAK_TEXT, "Loa hoạt động rõ ràng, chúc anh thượng lộ bình an!")
                        )
                    }
                }
                .show()
        }
        binding.btnSimpleMarkOil.setOnClickListener {
            val odo = prefs.totalOdoKm
            if (odo > 0f) {
                prefs.lastOilChangeKm = odo
                Toast.makeText(this, "Đã ghi nhận thay dầu tại mốc ${odo.toInt()} km!", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Đã đánh dấu vừa thay dầu! Anh có thể cập nhật số km ODO trong Cài đặt.", Toast.LENGTH_SHORT).show()
            }
            renderSimpleDashboard(lastTelemetry)
        }
        binding.btnSimpleMarkTire.setOnClickListener {
            prefs.lastTireCheckMs = System.currentTimeMillis()
            Toast.makeText(this, "Đã ghi nhận vừa kiểm tra/bơm 4 lốp hôm nay! Em sẽ nhắc lại sau 14 ngày.", Toast.LENGTH_SHORT).show()
            renderSimpleDashboard(lastTelemetry)
        }
        binding.btnSimpleGas.setOnClickListener {
            Toast.makeText(this, "⛽ Mẹo Fadil: Nắp bình xăng ở bên PHẢI (bên phụ), đổ xăng A95 nhé!", Toast.LENGTH_LONG).show()
            openMapSearch("cây xăng gần nhất")
        }
        binding.btnSimpleGarage.setOnClickListener {
            openMapSearch("gara sửa ô tô gần nhất")
        }
        binding.btnSimpleFindCar.setOnClickListener {
            val lat = prefs.lastParkedLat
            val lon = prefs.lastParkedLon
            if (lat == 0.0 && lon == 0.0) {
                Toast.makeText(this, "Chưa có tọa độ đỗ xe nào được lưu (chuyến nào có GPS lúc tắt máy sẽ tự ghim).", Toast.LENGTH_LONG).show()
            } else {
                runCatching {
                    val uri = Uri.parse("geo:$lat,$lon?z=16&q=$lat,$lon(Vị trí đỗ xe Fadil)")
                    startActivity(Intent(Intent.ACTION_VIEW, uri))
                }.onFailure {
                    Toast.makeText(this, "Không mở được ứng dụng bản đồ.", Toast.LENGTH_SHORT).show()
                }
            }
        }
        binding.btnSimpleRescue.setOnClickListener {
            showRescueBookDialog()
        }
        binding.btnQuickSetupWizard.setOnClickListener {
            showQuickSetupWizardDialog()
        }
        binding.btnQuickCheckPerms.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                runCatching {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                }
            } else {
                requestRuntimePermissionsIfNeeded()
                Toast.makeText(this, "Đã kiểm tra quyền Micro & Vị trí!", Toast.LENGTH_SHORT).show()
            }
            renderQuickSetupCard()
        }
        binding.btnSimpleVoiceGuide.setOnClickListener {
            showVoiceCheatSheetDialog()
        }
        binding.btnSimpleQuiet.setOnClickListener {
            if (prefs.isQuietModeActive()) {
                prefs.quietUntilMs = 0L
                Toast.makeText(this, "Đã tắt chế độ yên tĩnh, nhắc bình thường trở lại!", Toast.LENGTH_SHORT).show()
            } else {
                prefs.quietUntilMs = System.currentTimeMillis() + 60 * 60_000L
                Toast.makeText(this, "Đã bật Yên tĩnh 60 phút (chở bé ngủ). Vẫn giữ cảnh báo đỏ nguy hiểm!", Toast.LENGTH_LONG).show()
            }
            updateQuietButtonLabel()
        checkMediaVolumeForBeginner()
        }
        binding.tvSimpleRemindersList.setOnClickListener {
            val notes = prefs.getPendingStopReminders()
            if (notes.isNotEmpty()) {
                AlertDialog.Builder(this)
                    .setTitle("🔔 Việc chờ nhắc lúc dừng xe")
                    .setMessage(notes.joinToString("\n") { "• $it" })
                    .setPositiveButton("Đóng", null)
                    .setNegativeButton("Xóa tất cả") { _, _ ->
                        prefs.consumeAllStopReminders()
                        Toast.makeText(this, "Đã xóa hết việc chờ nhắc lúc dừng xe.", Toast.LENGTH_SHORT).show()
                        renderSimpleDashboard(lastTelemetry)
                    }
                    .show()
            } else {
                showQuickMaintenanceSummaryDialog()
            }
        }
        binding.btnSimpleMaintLog.setOnClickListener {
            showQuickMaintenanceSummaryDialog()
        }
        binding.btnQuickDismiss.setOnClickListener {
            prefs.quickSetupDismissed = true
            binding.cardQuickSetup.visibility = View.GONE
        }
    }

    private fun openMapSearch(query: String) {
        runCatching {
            val anchor = OnlineQuickLookupEngine.getBestAvailableCoords(this)
            val uri = if (anchor != null) {
                Uri.parse("geo:${String.format(Locale.US, "%.6f,%.6f", anchor.first, anchor.second)}?z=15&q=${Uri.encode(query)}")
            } else {
                Uri.parse("geo:0,0?z=15&q=${Uri.encode(query)}")
            }
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        }.onFailure {
            Toast.makeText(this, "Không mở được ứng dụng bản đồ để tìm $query.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun renderSimpleDashboard(data: TelemetryData?) {
        if (binding.svSimpleDashboard.visibility != View.VISIBLE) return

        // 1. Trạng thái Đèn Giao Thông (ẩn hoàn toàn rác -- ở chế độ OXPRO Độc lập)
        when {
            data == null || data.isOxproStandalone -> {
                binding.tvSimpleHealthIcon.text = "🟢"
                binding.tvSimpleHealthTitle.text = "OXPRO Độc lập • Sẵn sàng"
                binding.tvSimpleHealthTitle.setTextColor(0xFF4ADE80.toInt())
                val spd = data?.speedKmh?.let { "Tốc độ GPS: $it km/h" } ?: "GPS & Trợ lý giọng nói đang trực"
                binding.tvSimpleHealthSubtitle.text = "$spd • Chưa cắm cục OBD2 (vẫn dẫn đường & nhắc chống quên bình thường)"
                binding.tvSimpleFuelEst.text = "💡 Mẹo: Nói \"lát dừng xe nhắc anh...\" để em nhắc khi tắt máy"
                binding.cardSimpleHealth.setCardBackgroundColor(0xFF122136.toInt())
            }
            data.alertLevel == AlertLevel.DANGER -> {
                binding.tvSimpleHealthIcon.text = "🔴"
                binding.tvSimpleHealthTitle.text = "Cần dừng kiểm tra ngay!"
                binding.tvSimpleHealthTitle.setTextColor(0xFFFCA5A5.toInt())
                binding.tvSimpleHealthSubtitle.text = data.activeAlertText.ifBlank { "Động cơ hoặc bình điện đang báo nguy hiểm" }
                binding.cardSimpleHealth.setCardBackgroundColor(0xFF7F1D1D.toInt())
            }
            data.alertLevel == AlertLevel.WARNING -> {
                binding.tvSimpleHealthIcon.text = "🟡"
                binding.tvSimpleHealthTitle.text = "Cần lưu ý sớm"
                binding.tvSimpleHealthTitle.setTextColor(0xFFFDE047.toInt())
                binding.tvSimpleHealthSubtitle.text = data.activeAlertText.ifBlank { "Có cảnh báo nhẹ — chạy dịu ga và kiểm tra khi rảnh" }
                binding.cardSimpleHealth.setCardBackgroundColor(0xFF78350F.toInt())
            }
            else -> {
                binding.tvSimpleHealthIcon.text = "🟢"
                binding.tvSimpleHealthTitle.text = "Xe khỏe • Chạy yên tâm"
                binding.tvSimpleHealthTitle.setTextColor(0xFF4ADE80.toInt())
                val ectStr = data.coolantTempC?.let { "Nước mát ${it}°C" } ?: "Máy ổn định"
                val voltStr = data.voltageV?.let { String.format(Locale.US, "Bình %.1fV", it) } ?: ""
                binding.tvSimpleHealthSubtitle.text = listOf(ectStr, voltStr).filter { it.isNotBlank() }.joinToString(" • ")
                binding.cardSimpleHealth.setCardBackgroundColor(0xFF122136.toInt())
            }
        }

        if (data != null && !data.isOxproStandalone) {
            val fuelPct = data.fuelLevelPct
            binding.tvSimpleFuelEst.text = if (fuelPct != null) {
                val estKm = ((fuelPct / 100.0) * 32.0 / 6.8 * 100.0).toInt().coerceAtLeast(0)
                "⛽ Mức xăng ~$fuelPct% — Đi được khoảng $estKm km"
            } else {
                "⛽ Tầm chạy ước tính: Chưa đọc được mức xăng từ cổng OBD2"
            }
        }

        // 2. Danh sách Nhắc chống quên & Bảo dưỡng
        val bullets = mutableListOf<String>()
        if (prefs.parkedTimerStartMs > 0L) {
            val parkedMin = ((System.currentTimeMillis() - prefs.parkedTimerStartMs) / 60_000L).coerceAtLeast(0L)
            if (parkedMin in 1L..1440L) {
                val durTxt = if (parkedMin >= 60L) "${parkedMin / 60}h ${parkedMin % 60}p" else "${parkedMin} phút"
                bullets.add("⏱️ Mốc gửi xe gần nhất: cách đây $durTxt")
            }
        }
        val stopNotes = prefs.getPendingStopReminders()
        if (stopNotes.isNotEmpty()) {
            bullets.add("🔔 Nhắc khi dừng xe: ${stopNotes.joinToString("; ")}")
        }
        val inspDays = DateReminderHelper.daysRemaining(prefs.inspectionDueDate)
        if (inspDays != null) {
            val label = when {
                inspDays < 0 -> "⚠️ Đăng kiểm ĐÃ QUÁ HẠN ${-inspDays} ngày!"
                inspDays <= 14 -> "🟡 Đăng kiểm còn $inspDays ngày (${prefs.inspectionDueDate})"
                else -> "🟢 Đăng kiểm còn $inspDays ngày"
            }
            bullets.add(label)
        }
        val insDays = DateReminderHelper.daysRemaining(prefs.insuranceDueDate)
        if (insDays != null && insDays <= 30) {
            bullets.add(if (insDays < 0) "⚠️ Bảo hiểm ĐÃ QUÁ HẠN!" else "🟡 Bảo hiểm còn $insDays ngày")
        }
        if (prefs.totalOdoKm > 0f && prefs.lastOilChangeKm > 0f) {
            val left = prefs.oilIntervalKm - (prefs.totalOdoKm - prefs.lastOilChangeKm).toInt()
            bullets.add(if (left <= 0) "🔴 Đã đến hạn thay dầu máy!" else if (left <= 500) "🟡 Còn ~$left km thay dầu máy" else "🟢 Dầu máy còn ~$left km")
        }
        val tireAgeDays = if (prefs.lastTireCheckMs > 0L) ((System.currentTimeMillis() - prefs.lastTireCheckMs) / 86_400_000L).toInt() else -1
        bullets.add(
            when {
                tireAgeDays < 0 -> "🛞 Chưa ghi lịch kiểm tra áp suất lốp (bấm Đã bơm lốp sau khi bơm)"
                tireAgeDays >= 14 -> "🟡 Đã $tireAgeDays ngày chưa kiểm tra/bơm 4 lốp"
                else -> "🟢 Đã kiểm tra lốp cách đây $tireAgeDays ngày"
            }
        )
        val monthFuelVnd = FuelLedgerRepository(this).getCurrentMonthTotalVnd()
        if (monthFuelVnd > 0L) {
            bullets.add("⛽ Tiền xăng tháng này: ${FuelLedgerRepository(this).formatVnd(monthFuelVnd)}")
        }
        binding.tvSimpleRemindersList.text = bullets.joinToString("\n")
    }

    private fun showRescueBookDialog() {
        val coords = OnlineQuickLookupEngine.getBestAvailableCoords(this)
        val coordLine = if (coords != null) {
            String.format(Locale.US, "📍 Tọa độ hiện tại: %.5f, %.5f", coords.first, coords.second)
        } else {
            "📍 Chưa bắt được tọa độ GPS hiện tại"
        }
        val familyPhone = prefs.emergencyContactPhone.ifBlank { "Chưa lưu" }
        val garagePhone = prefs.favoriteGaragePhone.ifBlank { "Chưa lưu" }

        val guide = buildString {
            appendLine(coordLine)
            appendLine("👨‍👩‍👧 Người thân: $familyPhone")
            appendLine("🔧 Gara quen: $garagePhone")
            appendLine()
            appendLine("1️⃣ Xịt lốp giữa đường:")
            appendLine("• Bật đèn tam giác khẩn cấp, tấp gọn sát lề phẳng, về số P, kéo phanh tay.")
            appendLine("• Nếu không tự thay được lốp dự phòng, gọi gara quen hoặc cứu hộ lốp lưu động.")
            appendLine()
            appendLine("2️⃣ Đề không nổ máy:")
            appendLine("• Kiểm tra cần số đã ở P chưa, đạp chặt chân phanh, xoay nhẹ vô-lăng nếu bị khóa cổ.")
            appendLine("• Nếu đèn taplo mờ/tạch tạch -> yếu bình ắc quy, cần câu bình.")
            appendLine()
            appendLine("3️⃣ Đèn báo ĐỎ trên taplo (nhiệt độ / nhớt / phanh):")
            appendLine("• Tấp lề an toàn, tắt máy ngay, KHÔNG mở nắp két nước khi máy còn nóng!")
        }

        val builder = AlertDialog.Builder(this)
            .setTitle("🆘 Sổ cứu hộ nhanh 1 chạm")
            .setMessage(guide)
            .setNeutralButton("📩 Gửi SMS vị trí") { _, _ -> sendRescueSms(coords) }

        if (prefs.emergencyContactPhone.isNotBlank()) {
            builder.setPositiveButton("📞 Gọi người thân") { _, _ ->
                runCatching {
                    startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:${prefs.emergencyContactPhone}")))
                }
            }
        } else {
            builder.setPositiveButton("Đóng", null)
        }

        if (prefs.favoriteGaragePhone.isNotBlank()) {
            builder.setNegativeButton("📞 Gọi gara quen") { _, _ ->
                runCatching {
                    startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:${prefs.favoriteGaragePhone}")))
                }
            }
        } else {
            builder.setNegativeButton("🔧 Tìm gara gần nhất") { _, _ ->
                openMapSearch("gara sửa ô tô gần nhất")
            }
        }
        builder.show()
    }

    private fun showEditEmergencyPhonesDialog() {
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            val p = (16 * resources.displayMetrics.density).toInt()
            setPadding(p, p / 2, p, 0)
        }
        val etFamily = EditText(this).apply {
            hint = "Số điện thoại người thân (vd: 0912345678)"
            inputType = android.text.InputType.TYPE_CLASS_PHONE
            setText(prefs.emergencyContactPhone)
        }
        val etGarage = EditText(this).apply {
            hint = "Số điện thoại gara / thợ quen"
            inputType = android.text.InputType.TYPE_CLASS_PHONE
            setText(prefs.favoriteGaragePhone)
        }
        box.addView(etFamily)
        box.addView(etGarage)

        AlertDialog.Builder(this)
            .setTitle("✏️ Lưu số điện thoại cứu hộ")
            .setView(box)
            .setPositiveButton("Lưu") { _, _ ->
                prefs.emergencyContactPhone = etFamily.text.toString().trim()
                prefs.favoriteGaragePhone = etGarage.text.toString().trim()
                Toast.makeText(this, "Đã lưu số cứu hộ nhanh!", Toast.LENGTH_SHORT).show()
                showRescueBookDialog()
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun renderQuickSetupCard() {
        if (prefs.quickSetupDismissed) {
            binding.cardQuickSetup.visibility = View.GONE
            return
        }
        val hasPhones = prefs.emergencyContactPhone.isNotBlank() || prefs.favoriteGaragePhone.isNotBlank()
        val hasDates = prefs.inspectionDueDate.isNotBlank() || prefs.insuranceDueDate.isNotBlank()
        val hasOdo = prefs.totalOdoKm > 0f
        val hasOverlay = Settings.canDrawOverlays(this)
        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val hasLoc = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val allPerms = hasOverlay && hasMic && hasLoc

        if (hasPhones && hasDates && hasOdo && allPerms) {
            binding.cardQuickSetup.visibility = View.GONE
            return
        }
        binding.cardQuickSetup.visibility = View.VISIBLE
        binding.btnQuickCheckPerms.visibility = if (allPerms) View.GONE else View.VISIBLE
        val lines = listOf(
            "${if (hasPhones) "🟢" else "🟡"} Số người thân / gara quen",
            "${if (hasDates) "🟢" else "🟡"} Hạn đăng kiểm & bảo hiểm",
            "${if (hasOdo) "🟢" else "🟡"} Công-tơ-mét ODO (để tự đếm lịch thay dầu)",
            "${if (allPerms) "🟢" else "🔴"} 3 quyền sống còn: HUD nổi${if (hasOverlay) "✓" else "✗"}, Mic${if (hasMic) "✓" else "✗"}, GPS${if (hasLoc) "✓" else "✗"}"
        )
        binding.tvQuickSetupStatus.text = lines.joinToString("\n")
    }

    private fun showQuickSetupWizardDialog() {
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            val p = (16 * resources.displayMetrics.density).toInt()
            setPadding(p, p / 2, p, 0)
        }
        val etFamily = EditText(this).apply {
            hint = "1. Số ĐT người thân (vd: 0912345678)"
            inputType = android.text.InputType.TYPE_CLASS_PHONE
            setText(prefs.emergencyContactPhone)
        }
        val etGarage = EditText(this).apply {
            hint = "2. Số ĐT gara / thợ quen"
            inputType = android.text.InputType.TYPE_CLASS_PHONE
            setText(prefs.favoriteGaragePhone)
        }
        val etInsp = EditText(this).apply {
            hint = "3. Hạn đăng kiểm (dd/MM/yyyy, vd: 15/06/2027)"
            setText(prefs.inspectionDueDate)
        }
        val etOdo = EditText(this).apply {
            hint = "4. Công-tơ-mét ODO hiện tại (km, vd: 45000)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            if (prefs.totalOdoKm > 0f) setText(prefs.totalOdoKm.toInt().toString())
        }
        box.addView(etFamily)
        box.addView(etGarage)
        box.addView(etInsp)
        box.addView(etOdo)

        AlertDialog.Builder(this)
            .setTitle("⚡ Thiết lập nhanh 60 giây")
            .setView(box)
            .setPositiveButton("Lưu tất cả") { _, _ ->
                prefs.emergencyContactPhone = etFamily.text.toString().trim()
                prefs.favoriteGaragePhone = etGarage.text.toString().trim()
                val inspRaw = etInsp.text.toString().trim()
                if (inspRaw.isNotBlank()) prefs.inspectionDueDate = inspRaw
                val odoVal = etOdo.text.toString().replace(".", "").replace(",", "").toFloatOrNull()
                if (odoVal != null && odoVal > 0f) {
                    prefs.totalOdoKm = odoVal
                    if (prefs.lastOilChangeKm <= 0f) prefs.lastOilChangeKm = odoVal
                }
                Toast.makeText(this, "Đã lưu thiết lập chống quên thành công!", Toast.LENGTH_SHORT).show()
                renderSimpleDashboard(lastTelemetry)
            }
            .setNegativeButton("Để sau", null)
            .show()
    }

    private fun updateQuietButtonLabel() {
        if (prefs.isQuietModeActive()) {
            val minsLeft = ((prefs.quietUntilMs - System.currentTimeMillis()) / 60_000L).coerceAtLeast(1L)
            binding.btnSimpleQuiet.text = "🔔 Im ($minsLeft p)"
            binding.btnSimpleQuiet.backgroundTintList = android.content.res.ColorStateList.valueOf(0xFF7C3AED.toInt())
        } else {
            binding.btnSimpleQuiet.text = "🤫 Yên tĩnh 60p"
            binding.btnSimpleQuiet.backgroundTintList = android.content.res.ColorStateList.valueOf(0xFF334155.toInt())
        }
    }

    private fun sendRescueSms(coords: Pair<Double, Double>?) {
        val phone = prefs.emergencyContactPhone
        val body = if (coords != null) {
            val latStr = String.format(Locale.US, "%.5f", coords.first)
            val lonStr = String.format(Locale.US, "%.5f", coords.second)
            "Xe Fadil đang cần hỗ trợ tại: https://maps.google.com/?q=$latStr,$lonStr — nhờ kiểm tra giúp nhé!"
        } else {
            "Xe Fadil đang gặp sự cố nhưng GPS chưa bắt được tọa độ, nhờ gọi lại hỗ trợ giúp nhé!"
        }
        runCatching {
            val smsUri = if (phone.isNotBlank()) Uri.parse("smsto:$phone") else Uri.parse("smsto:")
            val smsIntent = Intent(Intent.ACTION_SENDTO, smsUri).apply {
                putExtra("sms_body", body)
            }
            startActivity(smsIntent)
        }.onFailure {
            Toast.makeText(this, "Không mở được ứng dụng tin nhắn SMS.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showVoiceCheatSheetDialog() {
        val msg = buildString {
            appendLine("1️⃣ Đi đường & Hỏi về xe Fadil (0ms offline):")
            appendLine("• \"Nắp bình xăng bên nào?\"")
            appendLine("• \"Bơm lốp bao nhiêu cân?\"")
            appendLine("• \"Đỗ xe trên dốc thế nào?\"")
            appendLine("• \"Đèn hình ấm trà / con cá / cục pin là gì?\"")
            appendLine("• \"Kiểm tra xe trước khi đi xa\"")
            appendLine()
            appendLine("2️⃣ Chống quên & Chi phí:")
            appendLine("• \"Lát dừng xe nhắc anh lấy đồ trong cốp\"")
            appendLine("• \"Bấm giờ gửi xe\" • \"Xe gửi mấy tiếng rồi?\"")
            appendLine("• \"Xe đỗ ở đâu?\" • \"Tháng này đổ bao nhiêu tiền xăng?\"")
            appendLine("• \"Xem nhắc việc\" / \"Xóa nhắc việc\"")
            appendLine()
            appendLine("3️⃣ Sự cố & Gia đình:")
            appendLine("• \"Gọi người thân\" • \"Gọi gara quen\"")
            appendLine("• \"Gửi vị trí cho người thân\"")
            appendLine("• \"Bé đang ngủ\" (yên tĩnh 60 phút, vẫn giữ báo đỏ)")
            appendLine("• \"Ngập nước\" / \"Nước rửa kính\" / \"Lốp dự phòng\"")
        }
        AlertDialog.Builder(this)
            .setTitle("🎙️ Câu lệnh giọng nói hay dùng")
            .setMessage(msg)
            .setPositiveButton("Đã rõ", null)
            .setNeutralButton("📚 Thư viện xe") { _, _ -> showCarLibraryDialog() }
            .show()
    }

    private fun showQuickMaintenanceSummaryDialog() {
        val odo = prefs.totalOdoKm.toInt()
        val oilLast = prefs.lastOilChangeKm.toInt()
        val cvtLast = prefs.lastCvtChangeKm.toInt()
        val tireAge = if (prefs.lastTireCheckMs > 0L) "${((System.currentTimeMillis() - prefs.lastTireCheckMs) / 86_400_000L).toInt()} ngày trước" else "Chưa ghi nhận"
        val lastFuel = FuelLedgerRepository(this).loadAll().firstOrNull()
        val fuelLine = if (lastFuel != null) {
            val d = ((System.currentTimeMillis() - lastFuel.timestampMs) / 86_400_000L).toInt().coerceAtLeast(0)
            "Cách đây $d ngày (${String.format(Locale.US, "%.1f", lastFuel.liters)}L • ${FuelLedgerRepository(this).formatVnd(lastFuel.totalVnd)})"
        } else "Chưa ghi lần nào"

        val liveT = obdService?.telemetry?.value
        val ecuOilLine = liveT?.oilTempC?.let {
            val tInt = it.toInt()
            val tag = when {
                it >= 130.0 -> " 🔴 Quá nhiệt!"
                it >= 120.0 -> " 🟡 Hơi nóng"
                else -> " ✅ Ổn định"
            }
            "🛢️ Nhiệt độ dầu máy ECU (22005C): ${tInt}°C$tag"
        }
        val acLine = liveT?.acPressureKpa?.let {
            val kpa = it.toInt()
            val tag = when {
                it < 180.0 -> " ⚠️ Thấp (nghi thiếu gas)"
                it >= 2400.0 -> " ⚠️ Quá áp (kiểm tra quạt giàn nóng)"
                else -> " ✅ Ổn định"
            }
            "❄️ Áp suất gas điều hòa (221144): $kpa kPa$tag"
        }
        val safeCvtLive = liveT?.customPidValue?.takeUnless { it <= -39.5 || ((liveT.rpm ?: 0) <= 50 && it <= -35.0) }
        val cvtLiveLine = if (safeCvtLive != null && liveT.customPidLabel.contains("CVT", ignoreCase = true)) {
            "🌡️ Nhiệt độ dầu CVT thực tế: ${String.format(Locale.US, "%.1f", safeCvtLive)}${liveT.customPidUnit}"
        } else null
        val catLine = liveT?.catalystTempC?.let { "🔥 Bầu xúc tác khí thải (013C): ${it.toInt()}°C" }
        val fanLine = liveT?.coolingFanPct?.let { "🌀 Lệnh quạt két nước (2211A1): ${it.toInt()}%" }
        val misfireLine = liveT?.misfireCylTotal?.let {
            val tag = if (it == 0) " ✅ Êm đều" else " ⚠️ Có bỏ máy"
            "⚡ Bỏ máy 4 xi-lanh (2211EA..ED): $it lần$tag"
        }

        val msg = buildString {
            appendLine("🚗 ODO hiện tại: ${if (odo > 0) "$odo km" else "Chưa nhập"}")
            if (ecuOilLine != null) appendLine(ecuOilLine)
            if (acLine != null) appendLine(acLine)
            if (cvtLiveLine != null) appendLine(cvtLiveLine)
            if (catLine != null) appendLine(catLine)
            if (fanLine != null) appendLine(fanLine)
            if (misfireLine != null) appendLine(misfireLine)
            appendLine("🛢️ Dầu máy (mỗi ${prefs.oilIntervalKm} km): thay gần nhất ở ${if (oilLast > 0) "$oilLast km" else "Chưa ghi"}")
            appendLine("⚙️ Dầu hộp số CVT (mỗi ${prefs.cvtIntervalKm} km): thay gần nhất ở ${if (cvtLast > 0) "$cvtLast km" else "Chưa ghi"}")
            appendLine("🛞 Kiểm tra/bơm 4 lốp: $tireAge")
            appendLine("⛽ Đổ xăng gần nhất: $fuelLine")
            appendLine()
            appendLine("📄 Đăng kiểm: ${prefs.inspectionDueDate.ifBlank { "Chưa điền" }}")
            appendLine("🛡️ Bảo hiểm TNDS: ${prefs.insuranceDueDate.ifBlank { "Chưa điền" }}")
        }
        AlertDialog.Builder(this)
            .setTitle("📋 Nhật ký bảo dưỡng nhanh")
            .setMessage(msg)
            .setPositiveButton("Đóng", null)
            .setNeutralButton("✏️ Sửa số ĐT cứu hộ") { _, _ -> showEditEmergencyPhonesDialog() }
            .setNegativeButton(if (prefs.childBackseatReminderEnabled) "👶 Tắt nhắc ghế sau" else "👶 Bật nhắc ghế sau") { _, _ ->
                prefs.childBackseatReminderEnabled = !prefs.childBackseatReminderEnabled
                Toast.makeText(
                    this,
                    if (prefs.childBackseatReminderEnabled) "Đã bật nhấn mạnh nhắc trẻ nhỏ hàng ghế sau!" else "Đã tắt nhấn mạnh nhắc trẻ nhỏ hàng ghế sau.",
                    Toast.LENGTH_SHORT
                ).show()
            }
            .show()
    }

    private fun checkMediaVolumeForBeginner() {
        val mcuVol = com.fadil.obdhud.obd.FytSyuCanbusBridge.liveMcuVolume
        val (curV, pct) = if (mcuVol != null) {
            val mcuMax = com.fadil.obdhud.service.OxproAccessibilityService.lastKnownMcuMax.coerceIn(10, 100)
            mcuVol to kotlin.math.round((mcuVol * 100f) / mcuMax.toFloat()).toInt().coerceIn(0, 100)
        } else {
            val am = getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager ?: return
            val maxV = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val cur = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
            cur to kotlin.math.round((cur * 100f) / maxV.toFloat()).toInt().coerceIn(0, 100)
        }
        if (pct < 20) {
            binding.btnSimpleFixVolume.visibility = View.VISIBLE
            binding.btnSimpleFixVolume.text = if (curV == 0) {
                "🔇 Loa đang tắt tiếng (0%) — Bấm để bật 60%"
            } else {
                "🔈 Loa đang quá nhỏ ($pct%) — Bấm để tăng lên 60%"
            }
        } else {
            binding.btnSimpleFixVolume.visibility = View.GONE
        }
    }

    private fun showCarLibraryDialog() {
        val cars = CarKnowledgeRepository.getAllCars(this)
        val guides = CarKnowledgeRepository.getAllGuides(this)
        val activeCar = CarKnowledgeRepository.getActiveCar(this)
        val vinLine = if (prefs.detectedVin.isNotBlank()) {
            CarKnowledgeRepository.decodeVinSummary(this, prefs.detectedVin)
        } else {
            "Chưa đọc được VIN từ OBD2"
        }
        val items = mutableListOf<String>()
        items.add("🚘 Chọn hồ sơ xe đang dùng (Hiện tại: ${activeCar.name})")
        items.add("🔍 VIN OBD2: $vinLine")
        items.add("──────── Hướng dẫn chi tiết offline ────────")
        guides.forEach { items.add("📘 ${it.title}") }

        AlertDialog.Builder(this)
            .setTitle("📚 Thư viện ô tô offline (${cars.size} dòng xe • ${guides.size} cẩm nang)")
            .setItems(items.toTypedArray()) { _, which ->
                when (which) {
                    0 -> showPickActiveCarDialog()
                    1 -> Toast.makeText(this, vinLine, Toast.LENGTH_LONG).show()
                    in 3 until items.size -> {
                        val g = guides[which - 3]
                        AlertDialog.Builder(this)
                            .setTitle("📘 ${g.title}")
                            .setMessage(g.steps)
                            .setPositiveButton("Đóng", null)
                            .show()
                    }
                }
            }
            .setNeutralButton("⚖️ So sánh xe") { _, _ ->
                val myCar = CarKnowledgeRepository.getActiveCar(this)
                val others = CarKnowledgeRepository.getAllCars(this).filter { it.id != myCar.id }
                val labels = others.map { "${it.name} (${it.brand})" }.toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle("⚖️ So sánh với ${myCar.name}")
                    .setItems(labels) { _, idx ->
                        AlertDialog.Builder(this)
                            .setTitle("⚖️ ${myCar.brand} vs ${others[idx].brand}")
                            .setMessage(CarKnowledgeRepository.compareCarsText(myCar, others[idx]))
                            .setPositiveButton("Đóng", null)
                            .show()
                    }
                    .setNegativeButton("Đóng", null)
                    .show()
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private fun showPickActiveCarDialog() {
        val cars = CarKnowledgeRepository.getAllCars(this)
        val names = cars.map { "${it.name} (${it.brand})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("🚘 Chọn dòng xe (xem thông số & áp dụng hỏi đáp)")
            .setItems(names) { _, which ->
                val car = cars[which]
                prefs.selectedCarId = car.id
                val detail = buildString {
                    appendLine("⛽ Nhiên liệu: ${car.fuelType}")
                    appendLine("🚪 Nắp bình xăng: ${car.fuelCapSide} • Bình ${car.tankLiters}")
                    appendLine("🛞 Áp suất lốp: ${car.tirePressureBar}")
                    appendLine("🛢️ Dầu máy: ${car.engineOilSpec} (mỗi ${car.oilIntervalKm} km)")
                    appendLine("⚙️ Hộp số: ${car.transmissionType} — ${car.transmissionNote}")
                    appendLine("🔋 Ắc quy: ${car.batterySpec}")
                    appendLine("💧 Nước làm mát: ${car.coolantNote}")
                    appendLine()
                    appendLine("⚠️ Bệnh hay gặp: ${car.commonIssues}")
                    appendLine("💡 Mẹo người mới: ${car.beginnerTips}")
                }
                AlertDialog.Builder(this)
                    .setTitle(car.name)
                    .setMessage(detail)
                    .setPositiveButton("Dùng xe này", null)
                    .show()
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

    private fun setupExpertTileHelpClicks() {
        fun bindTile(view: View, title: String, pids: List<String>, extraNote: String? = null) {
            val target = (view.parent as? View) ?: view
            target.isClickable = true
            target.isFocusable = true
            target.setOnClickListener {
                val live = ObdForegroundService.activeInstance?.telemetry?.value
                val (dlgTitle, dlgMsg) = com.fadil.obdhud.obd.ObdSensorCatalog.formatTileGuideDialog(
                    title = title,
                    pids = pids,
                    telemetry = live,
                    extraNote = extraNote
                )
                AlertDialog.Builder(this)
                    .setTitle("📖 $dlgTitle")
                    .setMessage(dlgMsg)
                    .setPositiveButton("Đã hiểu", null)
                    .setNeutralButton("Cẩm nang OBD2") { _, _ ->
                        startActivity(Intent(this, SettingsActivity::class.java))
                    }
                    .show()
            }
        }

        fun bindDirect(view: View, title: String, pids: List<String>, extraNote: String? = null) {
            view.isClickable = true
            view.isFocusable = true
            view.setOnClickListener {
                val live = ObdForegroundService.activeInstance?.telemetry?.value
                val (dlgTitle, dlgMsg) = com.fadil.obdhud.obd.ObdSensorCatalog.formatTileGuideDialog(
                    title = title,
                    pids = pids,
                    telemetry = live,
                    extraNote = extraNote
                )
                AlertDialog.Builder(this)
                    .setTitle("📖 $dlgTitle")
                    .setMessage(dlgMsg)
                    .setPositiveButton("Đã hiểu", null)
                    .setNeutralButton("Cẩm nang OBD2") { _, _ ->
                        startActivity(Intent(this, SettingsActivity::class.java))
                    }
                    .show()
            }
        }
        bindDirect(binding.gaugeEct, "Nhiệt độ nước làm mát (ECT)", listOf("0105"))
        bindDirect(binding.gaugeVolt, "Điện áp hệ thống / Ắc quy", listOf("0142"))
        bindDirect(binding.gaugeOilCvt, "Nhiệt độ Dầu máy ECU & Dầu hộp số CVT", listOf("22005C", "221940"))
        bindDirect(
            binding.gaugeFuel,
            "Mức xăng còn lại & Tầm chạy ước tính",
            listOf("012F"),
            extraNote = "• Cách tính tầm chạy: % mức xăng OBD2 × 32 lít chia cho L/100km trung bình chuyến (hoặc mặc định 6.8 L/100km)."
        )
        bindTile(binding.tvRpmVal, "Vòng tua động cơ (RPM)", listOf("010C"))
        bindTile(binding.tvSpeedVal, "Tốc độ xe OBD2", listOf("010D"))
        bindTile(binding.tvLoadThrottleVal, "Tải động cơ & Bướm ga", listOf("0104", "0111"))
        bindTile(binding.tvIatMapVal, "Khí nạp (IAT) & Áp suất cổ hút (MAP)", listOf("010F", "010B"))
        bindTile(binding.tvFuelTrimVal, "Hòa khí xăng-gió (STFT & LTFT)", listOf("0106", "0107"))
        bindTile(
            binding.tvFuelInstantVal,
            "Tiêu hao xăng tức thời & Trung bình chuyến",
            emptyList(),
            extraNote = "• Công thức: App tính theo Speed-Density (động cơ 1.4L Fadil, dựa trên MAP, IAT, RPM và hệ số hiệu suất nạp VE).\n" +
                "• Khi đứng nổ máy hiện L/giờ (chuẩn 0.6–1.3 L/h tùy bật hay tắt A/C); khi chạy hiện L/100km tức thời kèm trung bình chuyến (TB).\n" +
                "• Mẹo chuẩn hóa: Ghi ít nhất 2 lần đổ xăng trong Sổ xăng & VE để app tự hiệu chỉnh hệ số VE khớp sát thực tế xe bạn."
        )
        bindTile(
            binding.tvFuelRangeVal,
            "Mức xăng còn lại & Tầm chạy ước tính",
            listOf("012F"),
            extraNote = "• Cách tính số km còn đi được: Lấy % mức xăng OBD2 × 32 lít (dung tích bình chuẩn Fadil) chia cho mức L/100km trung bình chuyến (hoặc mặc định 6.8 L/100km khi mới khởi hành)."
        )
        bindTile(
            binding.tvFuelEcoVal,
            "Chi phí xăng chuyến & Điểm lái êm Eco",
            emptyList(),
            extraNote = "• Tiền xăng chuyến tính bằng Số lít tiêu thụ × Đơn giá xăng hiện tại (mặc định 21.500 đ/lít, tự cập nhật mỗi lần bạn ghi đổ xăng).\n" +
                "• Điểm Eco (0–100): Chấm độ mượt chân ga, vòng tua và phanh gấp. Chạy đều ga trên 85 điểm sẽ tiết kiệm xăng rõ rệt."
        )
        bindTile(binding.tvCustomVal, "Nhiệt dầu hộp số CVT & Dầu máy ECU", listOf("221940", "22005C"))
        bindTile(binding.tvAcFanVal, "Áp suất gas A/C & Quạt két nước", listOf("221144", "2211A1"))
        bindTile(binding.tvCatMafVal, "Bầu xúc tác khí thải & Lưu lượng khí nạp MAF", listOf("013C", "0110"))
        bindTile(binding.tvTimingO2Val, "Góc đánh lửa sớm & Cặp cảm biến Oxy S1/S2", listOf("010E", "0114", "0115"))
        bindTile(binding.tvMisfireVal, "Theo dõi bỏ máy 4 xi-lanh (Hiện tại & Lịch sử)", listOf("2211EA..ED", "221201..04"))
        bindTile(
            binding.tvAltSlopeVal,
            "Độ cao GPS, Độ dốc & Áp suất khí quyển Baro",
            listOf("0133"),
            extraNote = "• Độ cao & Độ dốc tính trực tiếp từ cảm biến GPS/áp kế, hỗ trợ cảnh báo leo đèo nặng và đổ đèo dài ở số D."
        )
        bindTile(binding.tvSinceClearVal, "Quãng đường & Số lần làm nóng sau xóa lỗi", listOf("0131", "0130"))
        bindTile(binding.tvEvapKnockVal, "Van hồi hơi xăng EVAP & Cảm biến gõ máy Knock", listOf("012E", "2211A6"))
    }

}
