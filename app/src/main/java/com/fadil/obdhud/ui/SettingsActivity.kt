package com.fadil.obdhud.ui

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.ArrayAdapter
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.fadil.obdhud.data.ConnectionMode
import com.fadil.obdhud.data.DateReminderHelper
import com.fadil.obdhud.data.EdgeLedMode
import com.fadil.obdhud.data.HudStyle
import com.fadil.obdhud.data.ObdProtocol
import android.view.View
import androidx.core.content.FileProvider
import com.fadil.obdhud.data.PrefsManager
import com.fadil.obdhud.data.SettingsBackupManager
import com.fadil.obdhud.obd.TripCsvLogger
import com.fadil.obdhud.databinding.ActivitySettingsBinding
import androidx.lifecycle.lifecycleScope
import com.fadil.obdhud.service.ObdForegroundService
import com.fadil.obdhud.updater.AppUpdater
import com.fadil.obdhud.BuildConfig
import com.fadil.obdhud.updater.UpdateDialogHelper
import com.fadil.obdhud.updater.UpdatePhase
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.launch
import java.io.File

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var prefs: PrefsManager
    private var manualCheckRequested = false

    private val btPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        updatePermissionStatusTexts()
        startService(Intent(this, ObdForegroundService::class.java).setAction(ObdForegroundService.ACTION_REFRESH_PREFS))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = PrefsManager(this)

        setupSpinners()
        loadValues()
        setupListeners()
    }

    override fun onResume() {
        super.onResume()
        updatePermissionStatusTexts()
    }

    private fun setupSpinners() {
        val protoLabels = ObdProtocol.entries.map { it.labelVi }
        binding.spProtocol.adapter =
            ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, protoLabels)

        val hudStyles = HudStyle.entries.map { it.labelVi }
        binding.spHudStyle.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, hudStyles)

        val ledModes = EdgeLedMode.entries.map { it.labelVi }
        binding.spEdgeLedMode.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, ledModes)


    }

    private fun loadValues() {
        binding.rbBluetooth.isChecked = prefs.connectionMode == ConnectionMode.BLUETOOTH_SPP
        binding.rbWifi.isChecked = prefs.connectionMode == ConnectionMode.WIFI_TCP
        binding.tvSelectedBt.text = if (prefs.btDeviceAddress.isNotBlank()) {
            "${prefs.btDeviceName} (${prefs.btDeviceAddress})"
        } else {
            "Chưa chọn dongle ELM327"
        }
        binding.etWifiHost.setText(prefs.wifiHost)
        binding.etWifiPort.setText(prefs.wifiPort.toString())
        binding.spProtocol.setSelection(ObdProtocol.entries.indexOf(prefs.obdProtocol).coerceAtLeast(0))
        binding.etPollDelay.setText(prefs.pollDelayMs.toString())
        binding.swAutoBoot.isChecked = prefs.autoStartOnBoot
        binding.swSilentAutoStartHideUi.isChecked = prefs.silentAutoStartHideUi

        // Overlay
        binding.spHudStyle.setSelection(HudStyle.entries.indexOf(prefs.hudStyle).coerceAtLeast(0))
        binding.swSmartAutoHud.isChecked = prefs.smartAutoHudEnabled
        binding.swNightDim.isChecked = prefs.nightDimmingEnabled
        binding.sbAlpha.progress = prefs.overlayAlphaPercent - 30
        binding.tvAlphaLabel.text = "Độ rõ cửa sổ nổi: ${prefs.overlayAlphaPercent}%"
        binding.sbFontSize.progress = prefs.overlayFontSp - 11
        binding.tvFontLabel.text = "Cỡ chữ HUD: ${prefs.overlayFontSp} sp"

        binding.cbEct.isChecked = prefs.showEct
        binding.cbVolt.isChecked = prefs.showVoltage
        binding.cbRpm.isChecked = prefs.showRpm
        binding.cbSpeed.isChecked = prefs.showSpeed
        binding.cbLoad.isChecked = prefs.showLoad
        binding.cbThrottle.isChecked = prefs.showThrottle
        binding.cbFuelTrim.isChecked = prefs.showFuelTrim
        binding.cbFuelEco.isChecked = prefs.showFuelEco
        binding.cbAltitudeSlope.isChecked = prefs.showAltitudeSlope
        binding.swEdgeLedEnabled.isChecked = prefs.edgeLedEnabled
        binding.spEdgeLedMode.setSelection(EdgeLedMode.entries.indexOf(prefs.edgeLedMode).coerceAtLeast(0))
        binding.sbLedThickness.progress = prefs.edgeLedThicknessDp - 3
        binding.tvLedThicknessLabel.text = "Độ dày viền LED: ${prefs.edgeLedThicknessDp} dp"
        binding.sbLedBrightness.progress = prefs.edgeLedBrightnessPct - 25
        binding.tvLedBrightnessLabel.text = "Độ sáng viền LED: ${prefs.edgeLedBrightnessPct}%" 

        // TTS Alerts
        binding.swTtsEnabled.isChecked = prefs.ttsEnabled
        binding.swWarmupAlert.isChecked = prefs.warmupAlertEnabled
        binding.swRapidHeat.isChecked = prefs.rapidHeatAlertEnabled
        binding.swStartupGreeting.isChecked = prefs.startupGreetingEnabled
        binding.etDriverName.setText(prefs.driverName)
        binding.etCustomGreeting.setText(prefs.customGreetingTemplate)
        binding.swRolloffReminder.isChecked = prefs.rolloffReminderEnabled
        binding.swBodySensorProbe.isChecked = prefs.bodySensorProbeEnabled
        binding.swDownhillAlert.isChecked = prefs.downhillAlertEnabled
        binding.swCrankingMonitor.isChecked = prefs.crankingMonitorEnabled
        binding.swHighRpmAlert.isChecked = prefs.highRpmAlertEnabled
        binding.swFanThermoWatch.isChecked = prefs.fanThermostatWatchEnabled
        binding.swOverheatGuide.isChecked = prefs.overheatGuideEnabled
        binding.swAcCutoffWarn.isChecked = prefs.acCutoffEarlyWarnEnabled
        binding.swFuelTrimWatch.isChecked = prefs.fuelTrimWatchEnabled
        binding.swFatigueReminder.isChecked = prefs.fatigueReminderEnabled
        binding.swCompanionMode.isChecked = prefs.companionModeEnabled
        binding.swAmbientMicWatch.isChecked = prefs.ambientMicWatchEnabled
        binding.swSpeedAutoVolume.isChecked = prefs.speedAutoVolumeEnabled
        binding.swAutoNightMood.isChecked = prefs.autoNightMoodEnabled
        binding.swReverseAutoHide.isChecked = prefs.reverseAutoHideEnabled
        binding.swCooldownAssist.isChecked = prefs.cooldownAssistEnabled
        binding.swIdlingAlert.isChecked = prefs.idlingAlertEnabled
        binding.etIdlingMin.setText(prefs.idlingAlertMinutes.toString())
        binding.swFuelEco.isChecked = prefs.fuelEcoEnabled
        binding.swAltitudeSlope.isChecked = prefs.altitudeSlopeEnabled
        binding.swHealthScore.isChecked = prefs.healthScoreEnabled
        binding.etFuelPrice.setText(prefs.fuelPriceVndPerLiter.toString())
        binding.swMaintenanceEnabled.isChecked = prefs.maintenanceReminderEnabled
        binding.swCsvLogging.isChecked = prefs.csvLoggingEnabled
        binding.etTotalOdo.setText(prefs.totalOdoKm.toInt().toString())
        binding.etOilInterval.setText(prefs.oilIntervalKm.toString())
        binding.etCvtInterval.setText(prefs.cvtIntervalKm.toString())
        binding.etInspectionDate.setText(prefs.inspectionDueDate)
        binding.etInsuranceDate.setText(prefs.insuranceDueDate)
        binding.swDateCountdown.isChecked = prefs.dateCountdownEnabled
        binding.swTripGoodbyeCard.isChecked = prefs.tripGoodbyeCardEnabled
        refreshCountdownSummary()
        binding.tvCrankingInfo.text = if (prefs.lastCrankingVoltV > 0f) {
            "Điện áp ắc quy lúc đề nổ gần nhất: %.2fV".format(prefs.lastCrankingVoltV)
        } else {
            "Điện áp ắc quy lúc đề nổ gần nhất: Chưa đo"
        }
        binding.etEctWarn.setText(prefs.ectWarnTempC.toString())
        binding.etEctDanger.setText(prefs.ectDangerTempC.toString())
        binding.etVoltRun.setText(prefs.voltRunningMin.toString())
        binding.etVoltAcc.setText(prefs.voltAccMin.toString())
        binding.etCooldown.setText(prefs.alertCooldownSec.toString())
        binding.etHyst.setText(prefs.ectHysteresisC.toString())


        binding.swAutoDownloadUpdate.isChecked = prefs.autoDownloadUpdate
    }

    @SuppressLint("BatteryLife")
    private fun setupListeners() {

        val tabs = listOf(
            binding.btnTabConn to binding.sectionConn,
            binding.btnTabHud to binding.sectionHud,
            binding.btnTabAlerts to binding.sectionAlerts,
            binding.btnTabSystem to binding.sectionSystem
        )
        fun selectTab(activeIdx: Int) {
            tabs.forEachIndexed { idx, (btn, sec) ->
                sec.visibility = if (idx == activeIdx) View.VISIBLE else View.GONE
                btn.setBackgroundColor(if (idx == activeIdx) 0xFF0284C7.toInt() else 0xFF334155.toInt())
            }
        }
        tabs.forEachIndexed { idx, (btn, _) -> btn.setOnClickListener { selectTab(idx) } }
        selectTab(0)

        binding.btnResetOilChange.setOnClickListener {
            val curOdo = binding.etTotalOdo.text.toString().toFloatOrNull() ?: prefs.totalOdoKm
            prefs.totalOdoKm = curOdo
            prefs.lastOilChangeKm = curOdo
            refreshCountdownSummary()
            Toast.makeText(this, "Đã đặt lại mốc thay dầu máy tại ${curOdo.toInt()} km", Toast.LENGTH_SHORT).show()
        }
        binding.btnResetCvtChange.setOnClickListener {
            val curOdo = binding.etTotalOdo.text.toString().toFloatOrNull() ?: prefs.totalOdoKm
            prefs.totalOdoKm = curOdo
            prefs.lastCvtChangeKm = curOdo
            refreshCountdownSummary()
            Toast.makeText(this, "Đã đặt lại mốc thay dầu CVT tại ${curOdo.toInt()} km", Toast.LENGTH_SHORT).show()
        }
        binding.btnExportBackup.setOnClickListener {
            SettingsBackupManager.exportToJson(this).fold(
                onSuccess = { f ->
                    Toast.makeText(this, "Đã sao lưu cài đặt (${f.name})", Toast.LENGTH_LONG).show()
                },
                onFailure = { Toast.makeText(this, "Lỗi sao lưu: ${it.message}", Toast.LENGTH_LONG).show() }
            )
        }
        binding.btnImportBackup.setOnClickListener {
            SettingsBackupManager.importFromJson(this).fold(
                onSuccess = { count ->
                    loadValues()
                    Toast.makeText(this, "Đã khôi phục $count mục cài đặt", Toast.LENGTH_LONG).show()
                },
                onFailure = { Toast.makeText(this, "Lỗi khôi phục: ${it.message}", Toast.LENGTH_LONG).show() }
            )
        }
        binding.btnShareLatestCsv.setOnClickListener {
            val latest = TripCsvLogger(this).listRecentLogs().firstOrNull()
            if (latest == null) {
                Toast.makeText(this, "Chưa có file nhật ký CSV nào", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", latest)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/csv"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(shareIntent, "Chia sẻ nhật ký chuyến đi CSV"))
        }

        binding.btnToggleAdvConn.setOnClickListener {
            val show = binding.rowAdvConn.visibility != View.VISIBLE
            binding.rowAdvConn.visibility = if (show) View.VISIBLE else View.GONE
            binding.btnToggleAdvConn.text = if (show) "Ẩn tùy chọn nâng cao ▴" else "Tùy chọn Wi-Fi & Nâng cao ▾"
        }
        binding.btnToggleAdvAlert.setOnClickListener {
            val show = binding.rowAdvAlert.visibility != View.VISIBLE
            binding.rowAdvAlert.visibility = if (show) View.VISIBLE else View.GONE
            binding.btnToggleAdvAlert.text = if (show) "Ẩn nâng cao ▴" else "Ngưỡng nâng cao ▾"
        }
        binding.btnPickBtDevice.setOnClickListener { showPairedBluetoothPicker() }
        binding.btnTestTts.setOnClickListener {
            startService(Intent(this, ObdForegroundService::class.java).setAction(ObdForegroundService.ACTION_TEST_TTS))
        }
        binding.btnTestGreeting.setOnClickListener {
            prefs.driverName = binding.etDriverName.text.toString()
            prefs.customGreetingTemplate = binding.etCustomGreeting.text.toString()
            startService(Intent(this, ObdForegroundService::class.java).setAction(ObdForegroundService.ACTION_TEST_GREETING))
        }

        binding.btnGrantOverlay.setOnClickListener {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        }

        binding.btnGrantAudio.setOnClickListener {
            btPermLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
        }

        binding.sbLedThickness.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                binding.tvLedThicknessLabel.text = "Độ dày viền LED: ${p + 3} dp"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        binding.sbLedBrightness.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                binding.tvLedBrightnessLabel.text = "Độ sáng viền LED: ${p + 25}%"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        binding.btnGrantBt.setOnClickListener {
            val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
            } else {
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            btPermLauncher.launch(perms)
        }

        binding.btnIgnoreBattery.setOnClickListener {
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName")
                    )
                )
            }.onFailure {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }

        binding.sbAlpha.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                binding.tvAlphaLabel.text = "Độ rõ cửa sổ nổi: ${p + 30}%"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        binding.sbFontSize.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                binding.tvFontLabel.text = "Cỡ chữ HUD: ${p + 11} sp"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        binding.btnCheckUpdate.setOnClickListener {
            val st = AppUpdater.state.value
            if (st.phase == UpdatePhase.READY_TO_INSTALL || st.phase == UpdatePhase.AVAILABLE || st.phase == UpdatePhase.DOWNLOADING) {
                UpdateDialogHelper.show(this)
            } else {
                manualCheckRequested = true
                AppUpdater.checkForUpdates(this, manual = true)
            }
        }
        lifecycleScope.launch {
            AppUpdater.state.collect { st ->
                if (st.statusMessage.isNotBlank()) {
                    binding.tvUpdateStatus.text = st.statusMessage
                }
                binding.btnCheckUpdate.isEnabled = st.phase != UpdatePhase.CHECKING
                binding.btnCheckUpdate.text = when (st.phase) {
                    UpdatePhase.CHECKING -> "Đang kiểm tra..."
                    UpdatePhase.READY_TO_INSTALL -> "Cài đặt bản mới ngay"
                    UpdatePhase.DOWNLOADING -> "Đang tải (${st.progressPercent}%)..."
                    else -> "Kiểm tra phiên bản mới"
                }

                if (manualCheckRequested) {
                    when (st.phase) {
                        UpdatePhase.UP_TO_DATE -> {
                            manualCheckRequested = false
                            Snackbar.make(
                                binding.root,
                                "Bạn đang ở phiên bản mới nhất (v${BuildConfig.VERSION_NAME})",
                                Snackbar.LENGTH_LONG
                            ).show()
                        }
                        UpdatePhase.AVAILABLE, UpdatePhase.DOWNLOADING, UpdatePhase.READY_TO_INSTALL -> {
                            manualCheckRequested = false
                            UpdateDialogHelper.show(this@SettingsActivity)
                        }
                        UpdatePhase.ERROR -> {
                            manualCheckRequested = false
                            Snackbar.make(binding.root, st.statusMessage, Snackbar.LENGTH_LONG).show()
                        }
                        else -> {}
                    }
                }
            }
        }

        binding.btnSaveSettings.setOnClickListener { saveAllAndNotifyService() }
        binding.btnBack.setOnClickListener { finish() }
    }

    private fun refreshCountdownSummary() {
        val dk = DateReminderHelper.formatCountdownLabel("Đăng kiểm", prefs.inspectionDueDate)
        val bh = DateReminderHelper.formatCountdownLabel("BH TNDS", prefs.insuranceDueDate)
        val oilRem = (prefs.oilIntervalKm - (prefs.totalOdoKm - prefs.lastOilChangeKm)).toInt()
        val cvtRem = (prefs.cvtIntervalKm - (prefs.totalOdoKm - prefs.lastCvtChangeKm)).toInt()
        binding.tvCountdownSummary.text = "$dk  |  $bh\nDầu máy còn: ${oilRem} km  •  Dầu CVT còn: ${cvtRem} km"
    }

    private fun updatePermissionStatusTexts() {
        val overlayOk = Settings.canDrawOverlays(this)
        binding.btnGrantOverlay.text = if (overlayOk) "Quyền Cửa sổ nổi: ĐÃ CẤP ✓" else "Cấp quyền Cửa sổ nổi"

        val btOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
        binding.btnGrantBt.text = if (btOk) "Quyền Bluetooth: ĐÃ CẤP ✓" else "Cấp quyền Bluetooth (Android 10-13+)"

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val batteryOk = pm.isIgnoringBatteryOptimizations(packageName)
        binding.btnIgnoreBattery.text =
            if (batteryOk) "Tắt tối ưu pin: ĐÃ BẬT ✓" else "Tắt tối ưu pin (Chống kill nền)"
        val audioOk = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        binding.btnGrantAudio.text =
            if (audioOk) "Quyền Nhạc: ĐÃ CẤP ✓" else "Cấp quyền Nhạc (Visualizer)"
    }

    @SuppressLint("MissingPermission")
    private fun showPairedBluetoothPicker() {
        val btManager = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btManager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            Toast.makeText(this, "Vui lòng bật Bluetooth trước", Toast.LENGTH_SHORT).show()
            return
        }
        val paired = runCatching { adapter.bondedDevices.toList() }.getOrElse {
            Toast.makeText(this, "Chưa có quyền đọc danh sách Bluetooth", Toast.LENGTH_SHORT).show()
            return
        }
        if (paired.isEmpty()) {
            Toast.makeText(this, "Chưa ghép đôi dongle ELM327 nào trong Cài đặt Bluetooth", Toast.LENGTH_LONG).show()
            return
        }

        val labels = paired.map { "${it.name ?: "Thiết bị không tên"} (${it.address})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Chọn Dongle OBD2 ELM327")
            .setItems(labels) { _, idx ->
                val dev = paired[idx]
                prefs.btDeviceName = dev.name ?: "OBDII"
                prefs.btDeviceAddress = dev.address
                binding.tvSelectedBt.text = "${prefs.btDeviceName} (${prefs.btDeviceAddress})"
            }
            .show()
    }

    private fun saveAllAndNotifyService() {
        prefs.connectionMode =
            if (binding.rbWifi.isChecked) ConnectionMode.WIFI_TCP else ConnectionMode.BLUETOOTH_SPP
        prefs.wifiHost = binding.etWifiHost.text.toString().ifBlank { "192.168.0.10" }
        prefs.wifiPort = binding.etWifiPort.text.toString().toIntOrNull() ?: 35000
        prefs.obdProtocol = ObdProtocol.entries[binding.spProtocol.selectedItemPosition]
        prefs.pollDelayMs = binding.etPollDelay.text.toString().toLongOrNull() ?: 100L
        prefs.autoStartOnBoot = binding.swAutoBoot.isChecked
        prefs.silentAutoStartHideUi = binding.swSilentAutoStartHideUi.isChecked

        prefs.hudStyle = HudStyle.entries[binding.spHudStyle.selectedItemPosition]
        prefs.smartAutoHudEnabled = binding.swSmartAutoHud.isChecked
        prefs.nightDimmingEnabled = binding.swNightDim.isChecked
        prefs.overlayAlphaPercent = binding.sbAlpha.progress + 30
        prefs.overlayFontSp = binding.sbFontSize.progress + 11
        prefs.showEct = binding.cbEct.isChecked
        prefs.showVoltage = binding.cbVolt.isChecked
        prefs.showRpm = binding.cbRpm.isChecked
        prefs.showSpeed = binding.cbSpeed.isChecked
        prefs.showLoad = binding.cbLoad.isChecked
        prefs.showThrottle = binding.cbThrottle.isChecked
        prefs.showFuelTrim = binding.cbFuelTrim.isChecked
        prefs.showFuelEco = binding.cbFuelEco.isChecked
        prefs.showAltitudeSlope = binding.cbAltitudeSlope.isChecked
        prefs.edgeLedEnabled = binding.swEdgeLedEnabled.isChecked
        prefs.edgeLedMode = EdgeLedMode.entries[binding.spEdgeLedMode.selectedItemPosition]
        prefs.edgeLedThicknessDp = binding.sbLedThickness.progress + 3
        prefs.edgeLedBrightnessPct = binding.sbLedBrightness.progress + 25

        prefs.ttsEnabled = binding.swTtsEnabled.isChecked
        prefs.warmupAlertEnabled = binding.swWarmupAlert.isChecked
        prefs.rapidHeatAlertEnabled = binding.swRapidHeat.isChecked
        prefs.startupGreetingEnabled = binding.swStartupGreeting.isChecked
        prefs.driverName = binding.etDriverName.text.toString()
        prefs.customGreetingTemplate = binding.etCustomGreeting.text.toString()
        prefs.rolloffReminderEnabled = binding.swRolloffReminder.isChecked
        prefs.bodySensorProbeEnabled = binding.swBodySensorProbe.isChecked
        prefs.downhillAlertEnabled = binding.swDownhillAlert.isChecked
        prefs.crankingMonitorEnabled = binding.swCrankingMonitor.isChecked
        prefs.highRpmAlertEnabled = binding.swHighRpmAlert.isChecked
        prefs.fanThermostatWatchEnabled = binding.swFanThermoWatch.isChecked
        prefs.overheatGuideEnabled = binding.swOverheatGuide.isChecked
        prefs.acCutoffEarlyWarnEnabled = binding.swAcCutoffWarn.isChecked
        prefs.fuelTrimWatchEnabled = binding.swFuelTrimWatch.isChecked
        prefs.fatigueReminderEnabled = binding.swFatigueReminder.isChecked
        prefs.companionModeEnabled = binding.swCompanionMode.isChecked
        prefs.ambientMicWatchEnabled = binding.swAmbientMicWatch.isChecked
        prefs.speedAutoVolumeEnabled = binding.swSpeedAutoVolume.isChecked
        prefs.autoNightMoodEnabled = binding.swAutoNightMood.isChecked
        prefs.reverseAutoHideEnabled = binding.swReverseAutoHide.isChecked
        prefs.cooldownAssistEnabled = binding.swCooldownAssist.isChecked
        prefs.idlingAlertEnabled = binding.swIdlingAlert.isChecked
        prefs.idlingAlertMinutes = binding.etIdlingMin.text.toString().toIntOrNull() ?: 5
        prefs.fuelEcoEnabled = binding.swFuelEco.isChecked
        prefs.altitudeSlopeEnabled = binding.swAltitudeSlope.isChecked
        prefs.healthScoreEnabled = binding.swHealthScore.isChecked
        prefs.fuelPriceVndPerLiter = binding.etFuelPrice.text.toString().toIntOrNull() ?: 21500
        prefs.maintenanceReminderEnabled = binding.swMaintenanceEnabled.isChecked
        prefs.csvLoggingEnabled = binding.swCsvLogging.isChecked
        prefs.totalOdoKm = binding.etTotalOdo.text.toString().toFloatOrNull() ?: prefs.totalOdoKm
        prefs.oilIntervalKm = binding.etOilInterval.text.toString().toIntOrNull() ?: 5000
        prefs.cvtIntervalKm = binding.etCvtInterval.text.toString().toIntOrNull() ?: 40000
        prefs.inspectionDueDate = binding.etInspectionDate.text.toString()
        prefs.insuranceDueDate = binding.etInsuranceDate.text.toString()
        prefs.dateCountdownEnabled = binding.swDateCountdown.isChecked
        prefs.tripGoodbyeCardEnabled = binding.swTripGoodbyeCard.isChecked
        prefs.ectWarnTempC = binding.etEctWarn.text.toString().toIntOrNull() ?: 100
        prefs.ectDangerTempC = binding.etEctDanger.text.toString().toIntOrNull() ?: 105
        prefs.voltRunningMin = binding.etVoltRun.text.toString().toFloatOrNull() ?: 12.8f
        prefs.voltAccMin = binding.etVoltAcc.text.toString().toFloatOrNull() ?: 11.8f
        prefs.alertCooldownSec = binding.etCooldown.text.toString().toIntOrNull() ?: 45
        prefs.ectHysteresisC = binding.etHyst.text.toString().toIntOrNull() ?: 3


        prefs.autoDownloadUpdate = binding.swAutoDownloadUpdate.isChecked

        startService(
            Intent(this, ObdForegroundService::class.java)
                .setAction(ObdForegroundService.ACTION_REFRESH_PREFS)
        )
        startService(
            Intent(this, ObdForegroundService::class.java)
                .setAction(ObdForegroundService.ACTION_RECONNECT)
        )
        Toast.makeText(this, "Đã lưu cài đặt và áp dụng ngay", Toast.LENGTH_SHORT).show()
        finish()
    }
}
