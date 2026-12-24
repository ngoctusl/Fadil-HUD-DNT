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
import com.fadil.obdhud.data.DtcItem
import com.fadil.obdhud.data.PrefsManager
import com.fadil.obdhud.data.TelemetryData
import com.fadil.obdhud.data.TripStats
import com.fadil.obdhud.databinding.ActivityMainBinding
import com.fadil.obdhud.dtc.AiDtcExplainer
import com.fadil.obdhud.service.ObdForegroundService
import com.fadil.obdhud.updater.AppUpdater
import com.fadil.obdhud.updater.UpdateDialogHelper
import com.fadil.obdhud.updater.UpdatePhase
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: PrefsManager
    private var obdService: ObdForegroundService? = null
    private var isBound = false
    private var collectJobs = mutableListOf<Job>()
    private var lastScannedDtcItems: List<DtcItem> = emptyList()
    private var lastDtcText: String = "Bấm 'Quét lỗi' để đọc Mode 03 (lỗi đã lưu) và Mode 07 (lỗi chờ) hoàn toàn offline."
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
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = PrefsManager(this)

        binding.gaugeEct.configure("NƯỚC LÀM MÁT", "°C", 40f, 120f)
        binding.gaugeVolt.configure("ĐIỆN ÁP HỆ THỐNG", "V", 10.5f, 15.5f)

        setupButtons()
        observeAppUpdates()
        requestRuntimePermissionsIfNeeded()
    }

    override fun onStart() {
        super.onStart()
        bindService(Intent(this, ObdForegroundService::class.java), serviceConnection, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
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
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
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

        binding.btnMonthlyReport.setOnClickListener {
            val report = obdService?.getMonthlyTripReport() ?: "Chưa kết nối dịch vụ OBD"
            AlertDialog.Builder(this)
                .setTitle("Sổ thống kê chuyến đi & tiền xăng theo tháng")
                .setMessage(report)
                .setPositiveButton("Đóng", null)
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
        binding.btnClearDtc.setOnClickListener { showClearDtcConfirmDialog() }
        binding.btnAiExplain.setOnClickListener { runAiExplainDtc() }
        binding.btnCustomPid.setOnClickListener { showCustomPidDialog() }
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
        if (prefs.altitudeSlopeEnabled || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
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

        binding.tvRiseRate.text = String.format(Locale.US, "dT/dt: %+.1f°C/phút", data.ectRiseRatePerMin)
        binding.tvRpmVal.text = data.rpm?.toString() ?: "--"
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
                        res.storedCodes.forEach {
                            appendLine("• ${it.code} [${it.severity}]: ${it.titleVi}")
                            if (it.descriptionVi.isNotBlank()) appendLine("  ${it.descriptionVi}")
                        }
                    }
                    if (res.pendingCodes.isNotEmpty()) {
                        appendLine("\n=== LỖI CHỜ (Mode 07) ===")
                        res.pendingCodes.forEach {
                            appendLine("• ${it.code} [${it.severity}]: ${it.titleVi}")
                            if (it.descriptionVi.isNotBlank()) appendLine("  ${it.descriptionVi}")
                        }
                    }
                }.trim()
            }
            binding.tvDtcOutput.text = lastDtcText
        }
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

    private fun runAiExplainDtc() {
        if (lastScannedDtcItems.isEmpty()) {
            Toast.makeText(this, "Hãy bấm Quét lỗi trước", Toast.LENGTH_SHORT).show()
            return
        }
        val key = prefs.aiApiKey
        if (key.isBlank()) {
            Toast.makeText(this, "Vui lòng nhập Gemini/Groq API Key trong Cài đặt", Toast.LENGTH_LONG).show()
            return
        }
        binding.tvDtcOutput.text = "Đang hỏi AI (${prefs.aiProvider}) giải thích mã lỗi..."
        lifecycleScope.launch {
            val res = AiDtcExplainer.explain(prefs.aiProvider, key, lastScannedDtcItems)
            lastDtcText = res.fold(
                onSuccess = { it },
                onFailure = { "Không thể gọi AI (cần có sóng 4G): ${it.message}" }
            )
            binding.tvDtcOutput.text = lastDtcText
        }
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
}
