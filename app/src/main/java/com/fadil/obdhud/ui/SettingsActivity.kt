package com.fadil.obdhud.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.media.projection.MediaProjectionManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import java.util.Locale
import android.os.PowerManager
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CompoundButton
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import android.view.LayoutInflater
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import com.fadil.obdhud.R
import com.fadil.obdhud.assistant.CarAppLauncher
import com.fadil.obdhud.data.ConnectionMode
import com.fadil.obdhud.data.CustomPidConfig
import com.fadil.obdhud.data.DateReminderHelper
import com.fadil.obdhud.data.EdgeLedMode
import com.fadil.obdhud.data.HudStyle
import com.fadil.obdhud.data.ObdProtocol
import android.view.View
import androidx.core.content.FileProvider
import com.fadil.obdhud.data.CarKnowledgeRepository
import com.fadil.obdhud.data.PrefsManager
import com.fadil.obdhud.data.TtsVoicePreset
import com.fadil.obdhud.data.SettingsBackupManager
import com.fadil.obdhud.obd.TripCsvLogger
import com.fadil.obdhud.databinding.ActivitySettingsBinding
import androidx.lifecycle.lifecycleScope
import com.fadil.obdhud.assistant.CabinNoiseSimulator
import com.fadil.obdhud.service.ObdForegroundService
import com.fadil.obdhud.updater.AppUpdater
import com.fadil.obdhud.BuildConfig
import com.fadil.obdhud.updater.UpdateDialogHelper
import com.fadil.obdhud.updater.UpdatePhase
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.launch
import com.fadil.obdhud.assistant.SpeakerVoiceprintEngine
import com.fadil.obdhud.assistant.SpeakerVoiceprintStore
import com.fadil.obdhud.assistant.HeadlessGeminiApiEngine
import com.fadil.obdhud.assistant.GroqApiEngine
import com.fadil.obdhud.assistant.VoiceModelDownloader
import com.fadil.obdhud.assistant.AlwaysOnVoiceWatcher
import com.fadil.obdhud.assistant.OxproSystemController
import com.fadil.obdhud.assistant.OnlineQuickLookupEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var prefs: PrefsManager
    private data class LivePreviewSnapshot(
        val hudStyle: HudStyle,
        val simpleBeginnerModeEnabled: Boolean,
        val smartAutoHudEnabled: Boolean,
        val nightDimmingEnabled: Boolean,
        val overlayOnTopOfVietmapEnabled: Boolean,
        val overlayAlphaPercent: Int,
        val widgetScalePercent: Int,
        val overlayFontSp: Int,
        val showEct: Boolean,
        val showVoltage: Boolean,
        val showRpm: Boolean,
        val showSpeed: Boolean,
        val showLoad: Boolean,
        val showThrottle: Boolean,
        val showFuelTrim: Boolean,
        val showFuelEco: Boolean,
        val showAltitudeSlope: Boolean,
        val showCvtOil: Boolean,
        val showFuelLevel: Boolean,
        val showCoolingFan: Boolean,
        val miniOverlayAlphaPercent: Int,
        val miniWidgetScalePercent: Int,
        val miniOverlayFontSp: Int,
        val miniShowSpeed: Boolean,
        val miniShowEct: Boolean,
        val miniShowVoltage: Boolean,
        val miniShowCvtOil: Boolean,
        val miniShowFuelLevel: Boolean,
        val miniShowRpm: Boolean,
        val miniShowCoolingFan: Boolean,
        val miniShowLoad: Boolean,
        val miniShowAltitudeSlope: Boolean,
        val edgeLedEnabled: Boolean,
        val edgeLedMode: EdgeLedMode,
        val edgeLedThicknessDp: Int,
        val edgeLedBrightnessPct: Int,
        val edgeLedBrightRgbPct: Int,
        val edgeLedBrightEqPct: Int,
        val edgeLedBrightWavePct: Int,
        val edgeLedBrightAuroraPct: Int,
        val edgeLedBrightCometPct: Int,
        val edgeLedBrightEnginePct: Int,
        val edgeLedAutoCycle: Boolean,
        val edgeLedComboEnabled: Boolean,
        val edgeLedAutoCycleSec: Int,
        val edgeLedSelectedModes: List<EdgeLedMode>,
        val ttsVoicePreset: TtsVoicePreset,
        val ttsSpeechRate: Float,
        val ttsPitch: Float,
        val ttsSoftPausesEnabled: Boolean,
        val ttsPreferOnlineVoice: Boolean,
        val ttsExactVoiceName: String,
        val geminiTtsEnabled: Boolean,
        val geminiTtsVoiceName: String,
        val replyWhileMusicPlayingEnabled: Boolean,
        val ttsDuckMusicEnabled: Boolean,
        val ttsDuckMusicPercent: Int
    )

    private var ttsSpinnerInitialized = false
    private var exactVoiceSpinnerInitialized = false
    private var geminiVoiceSpinnerInitialized = false
    @Volatile private var geminiPreviewTrack: android.media.AudioTrack? = null
    private val exactVoiceIds = mutableListOf<String>()
    private var previewTtsEngine: android.speech.tts.TextToSpeech? = null
    private var previewTtsReady = false
    private var hudSpinnerInitialized = false
    private var edgeLedSpinnerInitialized = false
    private var isBindingInitialValues = false
    private var hasSavedSettings = false
    private var previewDirty = false
    private var initialPreviewSnapshot: LivePreviewSnapshot? = null
    private val previewHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val livePreviewRunnable = Runnable { applyLivePreviewNow() }
    private var manualCheckRequested = false
    private var suppressMusicAecSwitchCallback = false
    private val keyTestExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "Fadil-KeyTest").apply { isDaemon = true }
    }

    private val btPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        updatePermissionStatusTexts()
        startService(Intent(this, ObdForegroundService::class.java).setAction(ObdForegroundService.ACTION_REFRESH_PREFS))
    }

    private val musicAecProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK && res.data != null) {
            prefs.twoChannelMusicAecEnabled = true
            val svcIntent = Intent(this, ObdForegroundService::class.java).apply {
                action = ObdForegroundService.ACTION_START_MUSIC_AEC_CAPTURE
                putExtra(ObdForegroundService.EXTRA_PROJECTION_RESULT_CODE, res.resultCode)
                putExtra(ObdForegroundService.EXTRA_PROJECTION_DATA, res.data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svcIntent)
            } else {
                startService(svcIntent)
            }
            Toast.makeText(this, "Đã bật Khử nhạc 2 kênh (AEC + AudioPlaybackCapture)", Toast.LENGTH_SHORT).show()
            binding.sectionVoice.tvTwoChannelMusicAecStatus.postDelayed({ updateMusicAecStatusUi() }, 550L)
        } else {
            suppressMusicAecSwitchCallback = true
            binding.sectionVoice.swTwoChannelMusicAec.isChecked = ObdForegroundService.isMusicAecCaptureActive
            suppressMusicAecSwitchCallback = false
            updateMusicAecStatusUi()
            Toast.makeText(this, "Chưa cấp quyền thu âm tham chiếu — đang dùng lọc mic 1 kênh", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = PrefsManager(this)

        initialPreviewSnapshot = capturePreviewSnapshot()
        isBindingInitialValues = true
        setupSpinners()
        loadValues()
        setupListeners()
        isBindingInitialValues = false
    }

    private val micTestLines = ArrayDeque<String>()

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            updatePermissionStatusTexts()
            updateOxproPermissionCard()
        }
    }

    override fun onResume() {
        super.onResume()
        updatePermissionStatusTexts()
        updateOxproPermissionCard()
        renderVoiceAiModelStatus(VoiceModelDownloader.refreshStatus(this))
        updateMusicAecStatusUi()
        OnlineQuickLookupEngine.prefetchWeatherContextAsync(this, lifecycleScope)
    }

    override fun onPause() {
        stopLiveMicTestMode()
        super.onPause()
    }

    private fun setupSpinners() {
        val protoLabels = ObdProtocol.entries.map { it.labelVi }
        binding.spProtocol.adapter =
            ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, protoLabels)

        val hudStyles = HudStyle.entries.map { it.labelVi }
        binding.spHudStyle.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, hudStyles)

        val ledModes = EdgeLedMode.entries.map { it.labelVi }
        binding.spEdgeLedMode.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, ledModes)

        val ttsStyles = TtsVoicePreset.entries.map { it.labelVi }
        binding.sectionVoice.spTtsVoiceStyle.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, ttsStyles)


    }

    private fun loadValues() {
        binding.rbBluetooth.isChecked = prefs.connectionMode == ConnectionMode.BLUETOOTH_SPP
        binding.rbBle.isChecked = prefs.connectionMode == ConnectionMode.BLUETOOTH_BLE
        binding.rbWifi.isChecked = prefs.connectionMode == ConnectionMode.WIFI_TCP
        binding.rbUsb.isChecked = prefs.connectionMode == ConnectionMode.USB_SERIAL
        updateConnectionModeHint()
        binding.etWifiHost.setText(prefs.wifiHost)
        binding.etWifiPort.setText(prefs.wifiPort.toString())
        binding.spProtocol.setSelection(ObdProtocol.entries.indexOf(prefs.obdProtocol).coerceAtLeast(0))
        binding.etPollDelay.setText(prefs.pollDelayMs.toString())
        binding.swAutoBoot.isChecked = prefs.autoStartOnBoot
        binding.swSilentAutoStartHideUi.isChecked = prefs.silentAutoStartHideUi

        // Overlay
        binding.spHudStyle.setSelection(HudStyle.entries.indexOf(prefs.hudStyle).coerceAtLeast(0))
        val curCar = CarKnowledgeRepository.getActiveCar(this)
        binding.btnSelectCarProfile.text = "🚘 Xe: ${curCar.name}"
        binding.btnSelectCarProfile.setOnClickListener {
            val cars = CarKnowledgeRepository.getAllCars(this)
            val labels = cars.map { "${it.name} (${it.brand})" }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle("🚘 Chọn dòng xe (có/không OBD2 đều dùng được)")
                .setItems(labels) { _, which ->
                    val picked = cars[which]
                    prefs.selectedCarId = picked.id
                    binding.btnSelectCarProfile.text = "🚘 Xe: ${picked.name}"
                    Toast.makeText(this, "Đã chuyển hồ sơ xe sang ${picked.name}. Mọi câu hỏi sẽ ưu tiên bám sát xe này!", Toast.LENGTH_LONG).show()
                }
                .setNegativeButton("Đóng", null)
                .show()
        }
        binding.btnCompareCars.setOnClickListener {
            val myCar = CarKnowledgeRepository.getActiveCar(this)
            val others = CarKnowledgeRepository.getAllCars(this).filter { it.id != myCar.id }
            val labels = others.map { "${it.name} (${it.brand})" }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle("⚖️ Chọn xe để so sánh với ${myCar.name}")
                .setItems(labels) { _, which ->
                    val other = others[which]
                    AlertDialog.Builder(this)
                        .setTitle("⚖️ ${myCar.brand} vs ${other.brand}")
                        .setMessage(CarKnowledgeRepository.compareCarsText(myCar, other))
                        .setPositiveButton("Đóng", null)
                        .show()
                }
                .setNegativeButton("Đóng", null)
                .show()
        }
        binding.swSimpleBeginnerMode.isChecked = prefs.simpleBeginnerModeEnabled
        binding.llTechAlertsGroup.visibility = if (prefs.simpleBeginnerModeEnabled) View.GONE else View.VISIBLE
        binding.btnToggleTechAlerts.text = if (binding.llTechAlertsGroup.visibility == View.VISIBLE) "⚙️ Ẩn cảnh báo kỹ thuật nâng cao ▴" else "⚙️ Tùy chọn cảnh báo kỹ thuật nâng cao ▸"
        binding.btnToggleTechAlerts.setOnClickListener {
            val show = binding.llTechAlertsGroup.visibility != View.VISIBLE
            binding.llTechAlertsGroup.visibility = if (show) View.VISIBLE else View.GONE
            binding.btnToggleTechAlerts.text = if (show) "⚙️ Ẩn cảnh báo kỹ thuật nâng cao ▴" else "⚙️ Tùy chọn cảnh báo kỹ thuật nâng cao ▸"
        }
        binding.swSmartAutoHud.isChecked = prefs.smartAutoHudEnabled
        binding.swNightDim.isChecked = prefs.nightDimmingEnabled
        binding.swOverlayOnTopVietmap.isChecked = prefs.overlayOnTopOfVietmapEnabled
        binding.sbAlpha.progress = prefs.overlayAlphaPercent - 30
        binding.tvAlphaLabel.text = "Độ rõ HUD đầy đủ: ${prefs.overlayAlphaPercent}%"
        val wScale = prefs.widgetScalePercent.coerceIn(60, 480)
        binding.sbWidgetScale.progress = wScale - 60
        binding.tvWidgetScaleLabel.text = "Kích cỡ khung HUD đầy đủ: $wScale%"
        binding.sbFontSize.progress = (prefs.overlayFontSp - 11).coerceIn(0, 61)
        binding.tvFontLabel.text = "Cỡ chữ HUD đầy đủ: ${prefs.overlayFontSp} sp"

        binding.cbEct.isChecked = prefs.showEct
        binding.cbVolt.isChecked = prefs.showVoltage
        binding.cbCvtOil.isChecked = prefs.showCvtOil
        binding.cbFuelLevel.isChecked = prefs.showFuelLevel
        binding.cbCoolingFan.isChecked = prefs.showCoolingFan
        binding.cbRpm.isChecked = prefs.showRpm
        binding.cbSpeed.isChecked = prefs.showSpeed
        binding.cbLoad.isChecked = prefs.showLoad
        binding.cbThrottle.isChecked = prefs.showThrottle
        binding.cbFuelTrim.isChecked = prefs.showFuelTrim
        binding.cbFuelEco.isChecked = prefs.showFuelEco
        binding.cbAltitudeSlope.isChecked = prefs.showAltitudeSlope

        // HUD Thu nhỏ (riêng biệt)
        binding.sbMiniAlpha.progress = prefs.miniOverlayAlphaPercent - 30
        binding.tvMiniAlphaLabel.text = "Độ rõ HUD thu nhỏ: ${prefs.miniOverlayAlphaPercent}%"
        val mScale = prefs.miniWidgetScalePercent.coerceIn(60, 480)
        binding.sbMiniScale.progress = mScale - 60
        binding.tvMiniScaleLabel.text = "Kích cỡ khung HUD thu nhỏ: $mScale%"
        binding.sbMiniFontSize.progress = (prefs.miniOverlayFontSp - 9).coerceIn(0, 63)
        binding.tvMiniFontLabel.text = "Cỡ chữ HUD thu nhỏ: ${prefs.miniOverlayFontSp} sp"
        binding.cbMiniSpeed.isChecked = prefs.miniShowSpeed
        binding.cbMiniEct.isChecked = prefs.miniShowEct
        binding.cbMiniVolt.isChecked = prefs.miniShowVoltage
        binding.cbMiniCvtOil.isChecked = prefs.miniShowCvtOil
        binding.cbMiniFuelLevel.isChecked = prefs.miniShowFuelLevel
        binding.cbMiniRpm.isChecked = prefs.miniShowRpm
        binding.cbMiniCoolingFan.isChecked = prefs.miniShowCoolingFan
        binding.cbMiniLoad.isChecked = prefs.miniShowLoad
        binding.cbMiniAltitudeSlope.isChecked = prefs.miniShowAltitudeSlope
        binding.swEdgeLedEnabled.isChecked = prefs.edgeLedEnabled
        binding.spEdgeLedMode.setSelection(EdgeLedMode.entries.indexOf(prefs.edgeLedMode).coerceAtLeast(0))
        binding.sbLedThickness.progress = prefs.edgeLedThicknessDp - 3
        binding.tvLedThicknessLabel.text = "Độ dày viền LED: ${prefs.edgeLedThicknessDp} dp"
        val masterBright = prefs.edgeLedBrightnessPct.coerceIn(25, 300)
        binding.sbLedBrightness.progress = ((masterBright - 25) / 5).coerceIn(0, 55)
        binding.tvLedBrightnessLabel.text = "Độ sáng tổng LED: ${masterBright}%"
        val bRgb = prefs.edgeLedBrightRgbPct.coerceIn(25, 300)
        binding.sbLedBrightRgb.progress = ((bRgb - 25) / 5).coerceIn(0, 55)
        binding.tvLedBrightRgbLabel.text = "Viền RGB 4 cạnh: ${bRgb}%"
        val bEq = prefs.edgeLedBrightEqPct.coerceIn(25, 300)
        binding.sbLedBrightEq.progress = ((bEq - 25) / 5).coerceIn(0, 55)
        binding.tvLedBrightEqLabel.text = "Cột sóng Equalizer: ${bEq}%"
        val bWave = prefs.edgeLedBrightWavePct.coerceIn(25, 300)
        binding.sbLedBrightWave.progress = ((bWave - 25) / 5).coerceIn(0, 55)
        binding.tvLedBrightWaveLabel.text = "Sóng lụa mờ: ${bWave}%"
        val bAurora = prefs.edgeLedBrightAuroraPct.coerceIn(25, 300)
        binding.sbLedBrightAurora.progress = ((bAurora - 25) / 5).coerceIn(0, 55)
        binding.tvLedBrightAuroraLabel.text = "Cực quang Maybach: ${bAurora}%"
        val bComet = prefs.edgeLedBrightCometPct.coerceIn(25, 300)
        binding.sbLedBrightComet.progress = ((bComet - 25) / 5).coerceIn(0, 55)
        binding.tvLedBrightCometLabel.text = "Tia sao chổi: ${bComet}%"
        val bEngine = prefs.edgeLedBrightEnginePct.coerceIn(25, 300)
        binding.sbLedBrightEngine.progress = ((bEngine - 25) / 5).coerceIn(0, 55)
        binding.tvLedBrightEngineLabel.text = "Theo vòng tua máy: ${bEngine}%"
        binding.swEdgeLedAutoCycle.isChecked = prefs.edgeLedAutoCycle
        binding.swEdgeLedCombo.isChecked = prefs.edgeLedComboEnabled
        binding.sbLedCycleSec.progress = ((prefs.edgeLedAutoCycleSec - 10) / 5).coerceIn(0, 22)
        binding.tvLedCycleSecLabel.text = "Chu kỳ tự đổi hiệu ứng: ${prefs.edgeLedAutoCycleSec} giây"
        val selModes = prefs.edgeLedSelectedModes.toSet()
        binding.cbLedRgb.isChecked = EdgeLedMode.MUSIC_REACTIVE in selModes
        binding.cbLedEq.isChecked = EdgeLedMode.MUSIC_EQ_OVERLAY in selModes
        binding.cbLedWave.isChecked = EdgeLedMode.MUSIC_WAVE_OVERLAY in selModes
        binding.cbLedAurora.isChecked = EdgeLedMode.VIP_AURORA_PULSE in selModes
        binding.cbLedComet.isChecked = EdgeLedMode.VIP_STROBE_BEAM in selModes
        binding.cbLedEngine.isChecked = EdgeLedMode.ENGINE_AMBIENT in selModes
        updateLedSelectedSummary()

        // TTS Alerts
        binding.sectionVoice.swTtsEnabled.isChecked = prefs.ttsEnabled
        ttsSpinnerInitialized = false
        binding.sectionVoice.spTtsVoiceStyle.setSelection(TtsVoicePreset.entries.indexOf(prefs.ttsVoicePreset).coerceAtLeast(0))
        val rateProg = ((prefs.ttsSpeechRate * 100f).toInt() - 70).coerceIn(0, 70)
        val pitchProg = ((prefs.ttsPitch * 100f).toInt() - 75).coerceIn(0, 60)
        binding.sectionVoice.sbTtsRate.progress = rateProg
        binding.sectionVoice.sbTtsPitch.progress = pitchProg
        binding.sectionVoice.tvTtsRateLabel.text = formatTtsRateLabel(prefs.ttsSpeechRate)
        binding.sectionVoice.tvTtsPitchLabel.text = formatTtsPitchLabel(prefs.ttsPitch)
        binding.sectionVoice.swTtsSoftPauses.isChecked = prefs.ttsSoftPausesEnabled
        binding.sectionVoice.cbTtsForceOfflineVoice.isChecked = !prefs.ttsPreferOnlineVoice
        binding.sectionVoice.cbTtsForceOfflineVoice.setOnCheckedChangeListener { _, isChecked ->
            prefs.ttsPreferOnlineVoice = !isChecked
            scheduleLivePreview(immediate = true)
        }
        setupGeminiFlashTtsControls()
        setupExactGoogleVoicePicker()
        com.fadil.obdhud.assistant.VoiceModelDownloader.cleanupLegacyOfflineTts(this)
        binding.sectionVoice.swReplyWhileMusicPlaying.isChecked = prefs.replyWhileMusicPlayingEnabled
        binding.sectionVoice.swTtsDuckMusic.isChecked = prefs.ttsDuckMusicEnabled
        val duckStep = (prefs.ttsDuckMusicPercent / 5).coerceIn(0, 20)
        binding.sectionVoice.sbTtsDuckMusic.progress = duckStep
        binding.sectionVoice.tvTtsDuckMusicLabel.text = formatTtsDuckLabel(duckStep * 5)
        updateTtsDuckSliderState(prefs.ttsDuckMusicEnabled)

        suppressMusicAecSwitchCallback = true
        binding.sectionVoice.swTwoChannelMusicAec.isChecked = prefs.twoChannelMusicAecEnabled && ObdForegroundService.isMusicAecCaptureActive
        suppressMusicAecSwitchCallback = false
        updateMusicAecStatusUi()
        binding.sectionVoice.swDpdfNetHeavyEnhancer.isChecked = prefs.dpdfNetHeavyEnhancerEnabled
        binding.sectionVoice.swAdaptiveAgc2.isChecked = prefs.adaptiveAgc2Enabled
        binding.sectionVoice.swCloudWhisperRescue.isChecked = prefs.cloudWhisperRescueEnabled
        updateHomeButtonCoordsStatusUi()
        binding.swWarmupAlert.isChecked = prefs.warmupAlertEnabled
        binding.swRapidHeat.isChecked = prefs.rapidHeatAlertEnabled
        binding.sectionVoice.swStartupGreeting.isChecked = prefs.startupGreetingEnabled
        binding.sectionVoice.etDriverName.setText(prefs.driverName)
        binding.sectionVoice.etGreetingDelaySec.setText(prefs.startupGreetingDelaySec.toString())
        binding.sectionVoice.etCustomGreeting.setText(prefs.customGreetingTemplate)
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
        binding.sectionVoice.swCompanionMode.isChecked = prefs.companionModeEnabled
        binding.sectionVoice.swAmbientMicWatch.isChecked = prefs.ambientMicWatchEnabled
        binding.sectionVoice.swAlwaysOnVoice.isChecked = prefs.alwaysOnVoiceEnabled
        binding.sectionVoice.swFarFieldCabinMic.isChecked = prefs.farFieldCabinMicEnabled
        val micSensPct = prefs.micSensitivityPercent
        binding.sectionVoice.sbMicSensitivity.max = 30
        binding.sectionVoice.sbMicSensitivity.progress = ((micSensPct - 50) / 10).coerceIn(0, 30)
        binding.sectionVoice.tvMicSensitivityLabel.text = formatMicSensitivityLabel(micSensPct)
        binding.sectionVoice.sbMicSensitivity.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                val pct = (50 + p * 10).coerceIn(50, 350)
                binding.sectionVoice.tvMicSensitivityLabel.text = formatMicSensitivityLabel(pct)
                if (fromUser) {
                    prefs.micSensitivityPercent = pct
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        binding.sectionVoice.btnTestMicAsr.setOnClickListener {
            if (AlwaysOnVoiceWatcher.isMicTestModeActive) {
                stopLiveMicTestMode()
            } else {
                startLiveMicTestMode()
            }
        }
        binding.btnEnableOxproAccessibility.setOnClickListener {
            OxproSystemController.openAccessibilitySettings(this)
        }
        binding.btnEnableOxproUsageStats.setOnClickListener {
            OxproSystemController.openUsageStatsSettings(this)
        }
        binding.btnEnableOxproWriteSettings.setOnClickListener {
            OxproSystemController.openWriteSettingsPermission(this)
        }
        binding.btnEnableOxproNotifListener.setOnClickListener {
            OxproSystemController.openNotificationListenerSettings(this)
        }
        binding.btnEnableOxproDeviceAdmin.setOnClickListener {
            OxproSystemController.requestDeviceAdmin(this)
        }
        binding.btnEnableOxproDndPolicy.setOnClickListener {
            OxproSystemController.openNotificationPolicySettings(this)
        }
        binding.btnScanOxproCanbus.setOnClickListener {
            launchDeepOxproCanbusScan()
        }
        binding.btnDumpSyuCanbusTable.setOnClickListener {
            launchOfficialSyuCanbusTableDump()
        }
        updateOxproPermissionCard()
        binding.sectionVoice.swAutoLearnVoices.isChecked = prefs.autoLearnNewVoices
        binding.sectionVoice.swOnlyReplyNamedVoices.isChecked = prefs.onlyReplyNamedVoices
        binding.sectionVoice.swWakeWordOnly.isChecked = prefs.wakeWordOnlyMode
        binding.sectionVoice.etCustomWakeWords.setText(prefs.customWakeWordsCsv)
        binding.sectionVoice.etGeminiApiKey.setText(prefs.geminiApiKey)
        binding.sectionVoice.swGeminiLiveEnabled.isChecked = prefs.geminiLiveEnabled
        binding.sectionVoice.swGeminiLiveEnabled.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked && binding.sectionVoice.etGeminiApiKey.text?.toString().orEmpty().trim().length < 20) {
                Toast.makeText(this, "💡 Hãy dán Gemini API Key (AIza...) ở ô trên để bật Gemini Live khi có mạng nhé!", Toast.LENGTH_LONG).show()
            }
        }
        binding.sectionVoice.btnTestGeminiKey.setOnClickListener {
            val rawKey = binding.sectionVoice.etGeminiApiKey.text?.toString().orEmpty().trim()
            binding.sectionVoice.btnTestGeminiKey.isEnabled = false
            binding.sectionVoice.tvGeminiKeyStatus.visibility = android.view.View.VISIBLE
            binding.sectionVoice.tvGeminiKeyStatus.setTextColor(android.graphics.Color.parseColor("#38BDF8"))
            binding.sectionVoice.tvGeminiKeyStatus.text = "⏳ Đang kiểm tra kết nối Gemini..."
            keyTestExecutor.execute {
                val (ok, msg) = runCatching { HeadlessGeminiApiEngine.testApiKey(rawKey) }
                    .getOrElse { false to "Lỗi kiểm tra kết nối: ${it.message ?: "không xác định"}" }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    binding.sectionVoice.btnTestGeminiKey.isEnabled = true
                    binding.sectionVoice.tvGeminiKeyStatus.setTextColor(
                        android.graphics.Color.parseColor(if (ok) "#4ADE80" else "#F87171")
                    )
                    binding.sectionVoice.tvGeminiKeyStatus.text = if (ok) "✅ $msg" else "⚠️ $msg"
                    if (ok) prefs.geminiApiKey = rawKey
                }
            }
        }
        binding.sectionVoice.swGroqEnabled.isChecked = prefs.groqEnabled
        binding.sectionVoice.etGroqApiKeys.setText(prefs.groqApiKeysRaw)
        binding.sectionVoice.etGroqModel.setText(prefs.groqPrimaryModel)
        refreshGroqStatusSummary()
        binding.sectionVoice.btnAddGroqKey.setOnClickListener { showAddGroqKeyDialog() }
        binding.sectionVoice.btnManageGroqKeys.setOnClickListener { showManageGroqKeysDialog() }
        binding.sectionVoice.btnTestGroqKeys.setOnClickListener {
            val raw = binding.sectionVoice.etGroqApiKeys.text?.toString().orEmpty()
            val model = binding.sectionVoice.etGroqModel.text?.toString().orEmpty().trim().ifBlank { GroqApiEngine.DEFAULT_MODEL }
            val parsed = GroqApiEngine.parseKeysFromRaw(raw)
            if (parsed.isEmpty()) {
                binding.sectionVoice.tvGroqKeyStatus.setTextColor(android.graphics.Color.parseColor("#F87171"))
                binding.sectionVoice.tvGroqKeyStatus.text = "⚠️ Chưa có khóa gsk_... hợp lệ để kiểm tra."
                return@setOnClickListener
            }
            binding.sectionVoice.btnTestGroqKeys.isEnabled = false
            binding.sectionVoice.tvGroqKeyStatus.setTextColor(android.graphics.Color.parseColor("#38BDF8"))
            binding.sectionVoice.tvGroqKeyStatus.text = "⏳ Đang kiểm tra ${parsed.size} Groq API Key..."
            keyTestExecutor.execute {
                val (ok, msg) = runCatching { GroqApiEngine.testAllKeys(raw, model) }
                    .getOrElse { false to "Lỗi kiểm tra: ${it.message ?: "không rõ"}" }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    binding.sectionVoice.btnTestGroqKeys.isEnabled = true
                    binding.sectionVoice.tvGroqKeyStatus.setTextColor(
                        android.graphics.Color.parseColor(if (ok) "#4ADE80" else "#F87171")
                    )
                    binding.sectionVoice.tvGroqKeyStatus.text = if (ok) "✅ $msg" else "⚠️ $msg"
                    if (ok) {
                        prefs.setGroqApiKeyList(parsed)
                        prefs.groqPrimaryModel = model
                        prefs.groqEnabled = binding.sectionVoice.swGroqEnabled.isChecked
                        binding.sectionVoice.etGroqApiKeys.setText(prefs.groqApiKeysRaw)
                    }
                }
            }
        }
        binding.sectionVoice.swCuriousStrangerNaming.isChecked = prefs.curiousStrangerNamingEnabled
        binding.sectionVoice.swBargeInListen.isChecked = prefs.bargeInPriorityListenEnabled
        binding.swSpeedAutoVolume.isChecked = prefs.speedAutoVolumeEnabled
        binding.sectionVoice.swContextAutoMusic.isChecked = prefs.contextAutoMusicEnabled
        binding.swCabinCareSound.isChecked = prefs.cabinCareSoundEnabled
        binding.swAutoNightMood.isChecked = prefs.autoNightMoodEnabled
        binding.swReverseAutoHide.isChecked = prefs.reverseAutoHideEnabled
        binding.swCooldownAssist.isChecked = prefs.cooldownAssistEnabled
        binding.swIdlingAlert.isChecked = prefs.idlingAlertEnabled
        binding.etIdlingMin.setText(prefs.idlingAlertMinutes.toString())
        binding.swAutoSkipYtAds.isChecked = prefs.autoSkipYouTubeAdsEnabled
        val ytModes = listOf("AUTO", "SMARTTUBE", "REVANCED", "YOUTUBE", "NEWPIPE")
        val ytLabels = listOf(
            "🔄 Tự động (ReVanced → YouTube → SmartTube)",
            "📺 SmartTube (Không quảng cáo)" + if (CarAppLauncher.isYouTubeModeInstalled(this, "SMARTTUBE")) " ✓" else "",
            "⚡ YouTube ReVanced / RVX" + if (CarAppLauncher.isYouTubeModeInstalled(this, "REVANCED")) " ✓" else "",
            "▶️ YouTube gốc (Google)" + if (CarAppLauncher.isYouTubeModeInstalled(this, "YOUTUBE")) " ✓" else "",
            "🎵 NewPipe / Pure Tuber" + if (CarAppLauncher.isYouTubeModeInstalled(this, "NEWPIPE")) " ✓" else ""
        )
        binding.sectionVoice.spPreferredYouTubeApp.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, ytLabels)
        binding.sectionVoice.spPreferredYouTubeApp.setSelection(ytModes.indexOf(prefs.preferredYouTubeApp.uppercase()).coerceAtLeast(0))
        val navModes = listOf("VIETMAP_LIVE", "GOOGLE_MAPS", "VIETMAP_S2", "GOFA", "NAVITEL", "AUTO")
        val navLabels = listOf(
            "🧭 Vietmap Live (Tra Google → Mở Vietmap)" + if (CarAppLauncher.isNavModeInstalled(this, "VIETMAP_LIVE")) " ✓" else "",
            "🗺️ Google Maps" + if (CarAppLauncher.isNavModeInstalled(this, "GOOGLE_MAPS")) " ✓" else "",
            "🛣️ Vietmap S2 / S1" + if (CarAppLauncher.isNavModeInstalled(this, "VIETMAP_S2")) " ✓" else "",
            "🚗 Gofa" + if (CarAppLauncher.isNavModeInstalled(this, "GOFA")) " ✓" else "",
            "📍 Navitel" + if (CarAppLauncher.isNavModeInstalled(this, "NAVITEL")) " ✓" else "",
            "🔄 Tự động (Vietmap Live → Google Maps → S2)"
        )
        binding.sectionVoice.spPreferredNavApp.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, navLabels)
        binding.sectionVoice.spPreferredNavApp.setSelection(navModes.indexOf(prefs.preferredNavApp.uppercase()).coerceAtLeast(0))
        binding.sectionVoice.swZingHiddenBgMode.isChecked = prefs.useFrozenZingHiddenPlayer
        binding.swOverspeedAlert.isChecked = prefs.overspeedAlertEnabled
        binding.etOverspeedLimit.setText(prefs.overspeedLimitKmh.toString())
        binding.swHeadlightReminder.isChecked = prefs.headlightReminderEnabled
        binding.swExitReminder.isChecked = prefs.exitReminderEnabled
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
        val vOff = prefs.voltOffsetV
        binding.sbVoltOffset.progress = ((vOff + 1.5f) * 10f).toInt().coerceIn(0, 30)
        binding.tvVoltOffsetVal.text = String.format(java.util.Locale.US, "Hiệu chỉnh bù lệch điện áp ắc quy: %+.1fV (so với đồng hồ VOM)", vOff)
        binding.etCooldown.setText(prefs.alertCooldownSec.toString())
        binding.etHyst.setText(prefs.ectHysteresisC.toString())


        binding.swAutoDownloadUpdate.isChecked = prefs.autoDownloadUpdate
        binding.cbAutoCheckAccessibility.isChecked = prefs.autoCheckAccessibilityEnabled
    }

    @SuppressLint("BatteryLife")
    private fun setupListeners() {
        binding.sectionVoice.btnOwnerVoiceStudio.setOnClickListener {
            showVoiceCalibrationStudioDialog()
        }
        binding.sectionVoice.btnManageVoiceProfiles.setOnClickListener {
            showVoiceProfileManagerDialog()
        }
        binding.sectionVoice.btnDownloadVoiceAi.setOnClickListener {
            val cur = VoiceModelDownloader.refreshStatus(this)
            if (cur.allReady) {
                renderVoiceAiModelStatus(cur)
                Toast.makeText(this, "✅ Đang dùng bộ 4 AI mới nhất (Zipformer 68M • GTCRN • VAD • CAM++) rồi!", Toast.LENGTH_SHORT).show()
            } else {
                val startMsg = when {
                    cur.asr68mReady && cur.sileroReady && cur.camPlusReady && !cur.gtcrnReady ->
                        "Đang tải AI khử ồn khoang lái GTCRN (0.5 MB)..."
                    cur.asr68mReady ->
                        "Đang tải bổ sung mô-đun GTCRN / VAD / CAM++..."
                    else ->
                        "Đang tải gói AI giọng nói Zipformer 68M + GTCRN (~61 MB)..."
                }
                Toast.makeText(this, startMsg, Toast.LENGTH_LONG).show()
                VoiceModelDownloader.ensureModelsAsync(this, lifecycleScope) {
                    notifyServiceReloadVoiceModels()
                    runOnUiThread {
                        val refreshed = VoiceModelDownloader.refreshStatus(this)
                        renderVoiceAiModelStatus(refreshed)
                        if (refreshed.allReady) {
                            Toast.makeText(this, "✅ Đã nâng cấp đầy đủ bộ 4 AI mới nhất (Zipformer 68M • GTCRN • VAD • CAM++)!", Toast.LENGTH_LONG).show()
                        } else if (refreshed.lastError.isNotBlank()) {
                            Toast.makeText(this, "⚠️ ${refreshed.lastError}", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }
        renderVoiceAiModelStatus(VoiceModelDownloader.refreshStatus(this))
        lifecycleScope.launch {
            VoiceModelDownloader.status.collect { st ->
                renderVoiceAiModelStatus(st)
            }
        }

        binding.tvUpdateHeaderTitle.text = "Cập nhật ứng dụng (Hiện tại: v${com.fadil.obdhud.BuildConfig.VERSION_NAME})"
        val tabs = listOf(
            binding.btnTabHud to binding.sectionHud,
            binding.btnTabAlerts to binding.sectionAlerts,
            binding.btnTabVoice to binding.sectionVoice.root,
            binding.btnTabConn to binding.sectionConn,
            binding.btnTabSystem to binding.sectionSystem
        )
        fun selectTab(activeIdx: Int) {
            tabs.forEachIndexed { idx, (btn, sec) ->
                sec.visibility = if (idx == activeIdx) View.VISIBLE else View.GONE
                btn.setBackgroundColor(if (idx == activeIdx) 0xFF0284C7.toInt() else 0xFF1E293B.toInt())
                btn.setTextColor(if (idx == activeIdx) 0xFFFFFFFF.toInt() else 0xFFCBD5E1.toInt())
            }
            binding.svSettingsScroll.post { binding.svSettingsScroll.scrollTo(0, 0) }
        }
        tabs.forEachIndexed { idx, (btn, _) -> btn.setOnClickListener { selectTab(idx) } }
        selectTab(0)

        // Các ngăn thu gọn kỹ thuật giúp giao diện người dùng luôn tinh gọn
        fun wireCollapsible(btn: android.widget.Button, box: View, closedLabel: String, openLabel: String, onOpen: (() -> Unit)? = null) {
            btn.setOnClickListener {
                val show = box.visibility != View.VISIBLE
                box.visibility = if (show) View.VISIBLE else View.GONE
                btn.text = if (show) openLabel else closedLabel
                if (show) onOpen?.invoke()
            }
        }
        wireCollapsible(binding.btnToggleLedPerEffect, binding.llLedPerEffectBox, "✨ Chỉnh độ sáng riêng từng kiểu LED ▸", "✨ Ẩn độ sáng riêng từng kiểu LED ▴")
        wireCollapsible(binding.btnToggleAlertEngineBox, binding.llAlertEngineBox, "⚙️ Ngưỡng cảnh báo & Kỹ thuật động cơ (Nâng cao) ▸", "⚙️ Ẩn ngưỡng & cảnh báo kỹ thuật ▴")
        wireCollapsible(binding.sectionVoice.btnToggleVoiceAiBox, binding.sectionVoice.llVoiceAiAdvancedBox, "🧠 AI (Gemini / Groq) & Lọc ồn nâng cao ▸", "🧠 Ẩn AI & Lọc ồn nâng cao ▴")
        wireCollapsible(binding.btnToggleConnTechBox, binding.llConnTechBox, "⚙️ PID mở rộng (OBD2 nâng cao) ▸", "⚙️ Ẩn PID mở rộng ▴")
        wireCollapsible(binding.btnToggleSystemSensorsBox, binding.sectionSensors, "🔬 Giám sát trực tiếp 27 Cảm biến OBD2 ▸", "🔬 Ẩn bảng 27 Cảm biến OBD2 ▴") {
            renderSensorsEncyclopediaTab()
        }

        binding.btnSensorsScanHidden.setOnClickListener { showCustomPidDialog() }
        binding.btnSensorsRefresh.setOnClickListener {
            renderSensorsEncyclopediaTab()
            Toast.makeText(this, "Đã cập nhật bảng 27 cảm biến OBD2", Toast.LENGTH_SHORT).show()
        }
        lifecycleScope.launch {
            while (true) {
                kotlinx.coroutines.delay(1000L)
                if (binding.sectionSensors.visibility == View.VISIBLE) {
                    updateSensorsTabLiveValues()
                }
            }
        }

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

        fun updateDemoBtnLabel() {
            val running = ObdForegroundService.activeInstance?.isDemoRunning() == true
            binding.btnConnDemoToggle.text = if (running) "⏹ Tắt Mô phỏng OBD2" else "🧪 Bật Mô phỏng OBD2"
        }
        updateDemoBtnLabel()
        binding.btnConnDemoToggle.setOnClickListener {
            val svc = ObdForegroundService.activeInstance
            if (svc != null) {
                val running = svc.toggleDemoMode()
                updateDemoBtnLabel()
                Toast.makeText(
                    this,
                    if (running) "Đang mô phỏng leo đèo (tự test HUD & giọng nói)" else "Đã tắt chế độ mô phỏng",
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                startService(Intent(this, ObdForegroundService::class.java).setAction(ObdForegroundService.ACTION_TOGGLE_DEMO))
                Toast.makeText(this, "Đã gửi lệnh bật/tắt chế độ mô phỏng", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnConnCustomPid.setOnClickListener { showCustomPidDialog() }
        fun resolveObdDeviceLabel(): String {
            return when (prefs.connectionMode) {
                ConnectionMode.BLUETOOTH_SPP -> {
                    val nm = prefs.btDeviceName.trim()
                    if (nm.isNotEmpty()) "$nm (BT SPP)" else "Chưa chọn cục Bluetooth"
                }
                ConnectionMode.BLUETOOTH_BLE -> {
                    val nm = prefs.btDeviceName.trim()
                    if (nm.isNotEmpty()) "$nm (BLE 4.0)" else "Chưa chọn cục BLE"
                }
                ConnectionMode.WIFI_TCP -> "Wi-Fi (${prefs.wifiHost}:${prefs.wifiPort})"
                ConnectionMode.USB_SERIAL -> "USB OTG (ELM327)"
            }
        }

        fun refreshObdCapabilityMatrixUi() {
            val sb = StringBuilder()

            // 1. NGUỒN CANBUS TỪ MÀN HÌNH (OXPRO X360 / FYT SYU)
            val canConnected = com.fadil.obdhud.obd.FytSyuCanbusBridge.isConnected
            val boxIdRaw = com.fadil.obdhud.obd.FytSyuCanbusBridge.liveCanBoxId
            val boxInfo = if (boxIdRaw != null) {
                val cid = boxIdRaw and 0xFFFF
                val car = (boxIdRaw ushr 16) and 0xFFFF
                " (CanBox #$cid • Car #$car)"
            } else ""
            sb.appendLine("📺 NGUỒN CANBUS TỪ MÀN HÌNH (OXPRO / FYT)$boxInfo")
            sb.appendLine(if (canConnected) "Trạng thái: ✅ Đang nhận tín hiệu trực tiếp từ màn hình" else "Trạng thái: ○ Chưa nhận tín hiệu Canbus màn hình")

            val hl = com.fadil.obdhud.obd.FytSyuCanbusBridge.liveHeadlightsOn
            val rev = com.fadil.obdhud.obd.FytSyuCanbusBridge.liveReverseState
            val doors = if (com.fadil.obdhud.obd.FytSyuCanbusBridge.hasDoorUpdate) {
                val openDesc = com.fadil.obdhud.obd.FytSyuCanbusBridge.buildOpenDoorsSummary()
                if (openDesc.isBlank()) "Đóng kín" else "Đang mở: $openDesc"
            } else "Sẵn sàng (chưa có cửa mở)"
            val canVolt = com.fadil.obdhud.obd.FytSyuCanbusBridge.liveCanbusBatteryVolt
            val canEct = com.fadil.obdhud.obd.FytSyuCanbusBridge.liveCanbusCoolantC
            val canPct201 = com.fadil.obdhud.obd.FytSyuCanbusBridge.liveCanbusAmbientTempC

            sb.appendLine("  • Đèn pha / ILL (MAIN[4]): ${when (hl) { true -> "Đang BẬT"; false -> "Đang TẮT"; else -> "Chờ tín hiệu" }}")
            sb.appendLine("  • Số lùi (MAIN[12]): ${when (rev) { true -> "Đang vào số lùi"; false -> "Bình thường"; else -> "Chờ tín hiệu" }}")
            sb.appendLine("  • 6 Cửa xe (CAN[0..5]): $doors")
            sb.appendLine("  • Điện áp ắc quy (CAN[203]): ${canVolt?.let { String.format(java.util.Locale.US, "%.1f V", it) } ?: "--"}")
            sb.appendLine("  • Nước làm mát (CAN[200]): ${canEct?.let { "$it °C" } ?: "--"}")
            if (canPct201 != null) {
                sb.appendLine("  • Thông số % Canbus (CAN[201]): $canPct201%")
            }

            sb.appendLine()

            // 2. NGUỒN OBD2 TỪ CỤC KẾT NỐI (HIỂN THỊ ĐÚNG TÊN CỤC)
            val dongleName = resolveObdDeviceLabel()
            val svc = ObdForegroundService.activeInstance
            val connState = svc?.connectionState?.value ?: com.fadil.obdhud.data.ConnectionState.DISCONNECTED
            val data = svc?.telemetry?.value
            val obdConnected = connState == com.fadil.obdhud.data.ConnectionState.CONNECTED && data != null && !data.isOxproStandalone

            sb.appendLine("🔌 NGUỒN OBD2 — Cục kết nối: $dongleName")
            val obdStatusStr = when {
                obdConnected -> "✅ Đang kết nối trực tiếp"
                connState == com.fadil.obdhud.data.ConnectionState.CONNECTING -> "⏳ Đang kết nối tới $dongleName..."
                else -> "○ Chưa kết nối cục OBD2"
            }
            sb.appendLine("Trạng thái: $obdStatusStr")
            if (obdConnected && data != null) {
                val spd = data.speedKmh?.let { "$it km/h" } ?: "--"
                val rpm = data.rpm?.let { "$it RPM" } ?: "--"
                val load = data.engineLoadPct?.let { "${it.toInt()}%" } ?: "--"
                val cvt = data.oilTempC?.let { "${it.toInt()} °C" } ?: "--"
                val fan = data.coolingFanPct?.let { "${it.toInt()}%" } ?: "--"
                val fuel = data.fuelLevelPct?.let { "$it%" } ?: "--"
                val ect = data.coolantTempC?.let { "$it °C" } ?: "--"
                val volt = data.voltageV?.let { String.format(java.util.Locale.US, "%.1f V", it) } ?: "--"
                sb.appendLine("  • Tốc độ: $spd | Vòng tua: $rpm | Tải máy: $load")
                sb.appendLine("  • Dầu hộp số CVT: $cvt | Quạt két nước: $fan | Xăng: $fuel")
                sb.appendLine("  • Nước làm mát: $ect | Ắc quy: $volt | Mã lỗi DTC: Sẵn sàng")
            } else {
                sb.appendLine("  • Chuyên đọc: Tốc độ, Vòng tua (RPM), Dầu hộp số CVT, Quạt két nước, Mức xăng, Tải động cơ & Đọc/Xóa mã lỗi DTC.")
            }

            val saved = prefs.obdCapabilityMatrix.trim()
            if (saved.isNotEmpty()) {
                sb.appendLine()
                sb.appendLine("📋 Chi tiết PID đã nhận trên $dongleName:")
                sb.append(saved)
            }
            binding.tvConnObdCapabilityMatrix.text = sb.toString().trim()
        }
        refreshObdCapabilityMatrixUi()
        binding.btnConnRefreshCapability.setOnClickListener {
            binding.btnConnRefreshCapability.isEnabled = false
            binding.btnConnRefreshCapability.text = "⏳ Đang quét chung..."
            lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { com.fadil.obdhud.obd.FytSyuCanbusBridge.connect(applicationContext) }
                val svc = ObdForegroundService.activeInstance
                if (svc != null && svc.connectionState.value == com.fadil.obdhud.data.ConnectionState.DISCONNECTED && prefs.btDeviceAddress.isNotBlank()) {
                    runCatching { svc.startConnection() }
                }
                kotlinx.coroutines.delay(900L)
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    refreshObdCapabilityMatrixUi()
                    binding.btnConnRefreshCapability.isEnabled = true
                    binding.btnConnRefreshCapability.text = "🔍 Quét chung (Canbus + OBD2)"
                    Toast.makeText(this@SettingsActivity, "Đã quét chung Canbus màn hình & OBD2", Toast.LENGTH_SHORT).show()
                }
            }
        }

        // Mục bật/tắt nhanh tùy chọn thông báo ngay gần tùy chỉnh OBD2 (đồng bộ 2 chiều với Tab 3 & Tab 4)
        var syncingQuickNotif = false
        fun syncQuickNotifFromDetail() {
            syncingQuickNotif = true
            binding.swQuickNotifTts.isChecked = binding.sectionVoice.swTtsEnabled.isChecked
            binding.swQuickNotifGreeting.isChecked = binding.sectionVoice.swStartupGreeting.isChecked
            binding.swQuickNotifTemp.isChecked = binding.swWarmupAlert.isChecked || binding.swRapidHeat.isChecked
            binding.swQuickNotifBattery.isChecked = binding.swCrankingMonitor.isChecked || binding.swCooldownAssist.isChecked
            binding.swQuickNotifSpeed.isChecked = binding.swOverspeedAlert.isChecked || binding.swHighRpmAlert.isChecked
            binding.swQuickNotifSafety.isChecked = binding.swRolloffReminder.isChecked || binding.swHeadlightReminder.isChecked || binding.swFatigueReminder.isChecked || binding.swExitReminder.isChecked
            binding.swQuickNotifMaint.isChecked = binding.swMaintenanceEnabled.isChecked || binding.swDateCountdown.isChecked
            binding.swQuickNotifCompanion.isChecked = binding.sectionVoice.swCompanionMode.isChecked || binding.sectionVoice.swAmbientMicWatch.isChecked
            syncingQuickNotif = false
        }
        syncQuickNotifFromDetail()

        binding.swQuickNotifTts.setOnCheckedChangeListener { _, on ->
            if (!syncingQuickNotif) binding.sectionVoice.swTtsEnabled.isChecked = on
        }
        binding.swQuickNotifGreeting.setOnCheckedChangeListener { _, on ->
            if (!syncingQuickNotif) binding.sectionVoice.swStartupGreeting.isChecked = on
        }
        binding.swQuickNotifTemp.setOnCheckedChangeListener { _, on ->
            if (!syncingQuickNotif) {
                binding.swWarmupAlert.isChecked = on
                binding.swRapidHeat.isChecked = on
            }
        }
        binding.swQuickNotifBattery.setOnCheckedChangeListener { _, on ->
            if (!syncingQuickNotif) {
                binding.swCrankingMonitor.isChecked = on
                binding.swCooldownAssist.isChecked = on
            }
        }
        binding.swQuickNotifSpeed.setOnCheckedChangeListener { _, on ->
            if (!syncingQuickNotif) {
                binding.swOverspeedAlert.isChecked = on
                binding.swHighRpmAlert.isChecked = on
            }
        }
        binding.swQuickNotifSafety.setOnCheckedChangeListener { _, on ->
            if (!syncingQuickNotif) {
                binding.swRolloffReminder.isChecked = on
                binding.swHeadlightReminder.isChecked = on
                binding.swFatigueReminder.isChecked = on
                binding.swExitReminder.isChecked = on
            }
        }
        binding.swQuickNotifMaint.setOnCheckedChangeListener { _, on ->
            if (!syncingQuickNotif) {
                binding.swMaintenanceEnabled.isChecked = on
                binding.swDateCountdown.isChecked = on
            }
        }
        binding.swQuickNotifCompanion.setOnCheckedChangeListener { _, on ->
            if (!syncingQuickNotif) {
                binding.sectionVoice.swCompanionMode.isChecked = on
                binding.sectionVoice.swAmbientMicWatch.isChecked = on
            }
        }
        binding.btnNotifAllOn.setOnClickListener {
            binding.sectionVoice.swTtsEnabled.isChecked = true
            binding.sectionVoice.swStartupGreeting.isChecked = true
            binding.swWarmupAlert.isChecked = true
            binding.swRapidHeat.isChecked = true
            binding.swCrankingMonitor.isChecked = true
            binding.swCooldownAssist.isChecked = true
            binding.swOverspeedAlert.isChecked = true
            binding.swHighRpmAlert.isChecked = true
            binding.swRolloffReminder.isChecked = true
            binding.swHeadlightReminder.isChecked = true
            binding.swFatigueReminder.isChecked = true
            binding.swExitReminder.isChecked = true
            binding.swMaintenanceEnabled.isChecked = true
            binding.swDateCountdown.isChecked = true
            binding.sectionVoice.swCompanionMode.isChecked = true
            binding.sectionVoice.swAmbientMicWatch.isChecked = true
            syncQuickNotifFromDetail()
            Toast.makeText(this, "Đã bật tất cả thông báo — bấm «Lưu & Áp dụng» để lưu", Toast.LENGTH_SHORT).show()
        }
        binding.btnNotifEmergencyOnly.setOnClickListener {
            binding.sectionVoice.swTtsEnabled.isChecked = true
            binding.sectionVoice.swStartupGreeting.isChecked = false
            binding.swWarmupAlert.isChecked = false
            binding.swRapidHeat.isChecked = true
            binding.swCrankingMonitor.isChecked = true
            binding.swCooldownAssist.isChecked = false
            binding.swOverspeedAlert.isChecked = true
            binding.swHighRpmAlert.isChecked = true
            binding.swRolloffReminder.isChecked = false
            binding.swHeadlightReminder.isChecked = false
            binding.swFatigueReminder.isChecked = false
            binding.swExitReminder.isChecked = false
            binding.swMaintenanceEnabled.isChecked = false
            binding.swDateCountdown.isChecked = false
            binding.sectionVoice.swCompanionMode.isChecked = false
            binding.sectionVoice.swAmbientMicWatch.isChecked = false
            syncQuickNotifFromDetail()
            Toast.makeText(this, "Chỉ giữ cảnh báo khẩn cấp (nhiệt/điện/quá tốc) — bấm «Lưu & Áp dụng»", Toast.LENGTH_SHORT).show()
        }
        binding.btnNotifAllOff.setOnClickListener {
            binding.sectionVoice.swTtsEnabled.isChecked = false
            binding.sectionVoice.swStartupGreeting.isChecked = false
            binding.swWarmupAlert.isChecked = false
            binding.swRapidHeat.isChecked = false
            binding.swCrankingMonitor.isChecked = false
            binding.swCooldownAssist.isChecked = false
            binding.swOverspeedAlert.isChecked = false
            binding.swHighRpmAlert.isChecked = false
            binding.swRolloffReminder.isChecked = false
            binding.swHeadlightReminder.isChecked = false
            binding.swFatigueReminder.isChecked = false
            binding.swExitReminder.isChecked = false
            binding.swMaintenanceEnabled.isChecked = false
            binding.swDateCountdown.isChecked = false
            binding.sectionVoice.swCompanionMode.isChecked = false
            binding.sectionVoice.swAmbientMicWatch.isChecked = false
            syncQuickNotifFromDetail()
            Toast.makeText(this, "Đã tắt toàn bộ thông báo — bấm «Lưu & Áp dụng» để lưu", Toast.LENGTH_SHORT).show()
        }
        binding.btnQuickNotifAdvanced.setOnClickListener {
            selectTab(2)
        }

        fun updateHudToggleBtnLabel() {
            val showing = ObdForegroundService.activeInstance?.isOverlayShowing() == true
            binding.btnHudToggleOverlay.text = if (showing) "🙈 Ẩn HUD nổi" else "🪟 Hiện HUD nổi"
        }
        updateHudToggleBtnLabel()
        binding.btnHudToggleOverlay.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "Vui lòng cấp quyền hiển thị trên ứng dụng khác", Toast.LENGTH_LONG).show()
                runCatching {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                }.onFailure {
                    Toast.makeText(this, "Đầu Android không mở được mục Cấp quyền hiển thị nổi, vui lòng bật thủ công trong Cài đặt.", Toast.LENGTH_LONG).show()
                }
                return@setOnClickListener
            }
            val svc = ObdForegroundService.activeInstance
            if (svc != null) {
                val nowShowing = !svc.isOverlayShowing()
                svc.setOverlayVisible(nowShowing)
                updateHudToggleBtnLabel()
                Toast.makeText(this, if (nowShowing) "Đã bật HUD nổi" else "Đã ẩn HUD nổi", Toast.LENGTH_SHORT).show()
            } else {
                startService(Intent(this, ObdForegroundService::class.java).setAction(ObdForegroundService.ACTION_SHOW_OVERLAY))
                Toast.makeText(this, "Đã gửi lệnh bật HUD nổi", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnToggleAdvAlert.setOnClickListener {
            val show = binding.rowAdvAlert.visibility != View.VISIBLE
            binding.rowAdvAlert.visibility = if (show) View.VISIBLE else View.GONE
            binding.btnToggleAdvAlert.text = if (show) "Ẩn nâng cao ▴" else "Ngưỡng nâng cao ▾"
        }
        binding.sbVoltOffset.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                val vOff = ((p - 15) / 10f).coerceIn(-1.5f, 1.5f)
                binding.tvVoltOffsetVal.text = String.format(java.util.Locale.US, "Hiệu chỉnh bù lệch điện áp ắc quy: %+.1fV (so với đồng hồ VOM)", vOff)
                if (fromUser) prefs.voltOffsetV = vOff
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        binding.btnPickBtDevice.setOnClickListener { showPairedBluetoothPicker() }
        listOf(binding.rbBluetooth, binding.rbBle, binding.rbWifi, binding.rbUsb).forEach { rb -> rb.setOnCheckedChangeListener { _, isChecked -> if (isChecked) updateConnectionModeHint() } }
        binding.sectionVoice.spTtsVoiceStyle.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!ttsSpinnerInitialized) {
                    ttsSpinnerInitialized = true
                    return
                }
                val preset = TtsVoicePreset.entries.getOrElse(position) { TtsVoicePreset.SWEET_YOUNG }
                val rProg = ((preset.defaultRate * 100f).toInt() - 70).coerceIn(0, 70)
                val pProg = ((preset.defaultPitch * 100f).toInt() - 75).coerceIn(0, 60)
                binding.sectionVoice.sbTtsRate.progress = rProg
                binding.sectionVoice.sbTtsPitch.progress = pProg
                binding.sectionVoice.tvTtsRateLabel.text = formatTtsRateLabel(preset.defaultRate)
                binding.sectionVoice.tvTtsPitchLabel.text = formatTtsPitchLabel(preset.defaultPitch)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        binding.sectionVoice.sbTtsRate.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                val rate = (70 + p) / 100f
                binding.sectionVoice.tvTtsRateLabel.text = formatTtsRateLabel(rate)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        binding.sectionVoice.sbTtsPitch.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                val pitch = (75 + p) / 100f
                binding.sectionVoice.tvTtsPitchLabel.text = formatTtsPitchLabel(pitch)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        binding.sectionVoice.swTtsDuckMusic.setOnCheckedChangeListener { _, isChecked ->
            updateTtsDuckSliderState(isChecked)
        }

        binding.sectionVoice.sbTtsDuckMusic.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                binding.sectionVoice.tvTtsDuckMusicLabel.text = formatTtsDuckLabel(p * 5)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        binding.sectionVoice.swTwoChannelMusicAec.setOnCheckedChangeListener { _, isChecked ->
            if (suppressMusicAecSwitchCallback) return@setOnCheckedChangeListener
            if (isChecked) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    suppressMusicAecSwitchCallback = true
                    binding.sectionVoice.swTwoChannelMusicAec.isChecked = false
                    suppressMusicAecSwitchCallback = false
                    Toast.makeText(this, "Khử nhạc 2 kênh yêu cầu Android 10 trở lên", Toast.LENGTH_SHORT).show()
                    return@setOnCheckedChangeListener
                }
                if (ObdForegroundService.isMusicAecCaptureActive) {
                    prefs.twoChannelMusicAecEnabled = true
                    updateMusicAecStatusUi()
                } else {
                    val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
                    if (mpm != null) {
                        runCatching {
                            musicAecProjectionLauncher.launch(mpm.createScreenCaptureIntent())
                        }.onFailure {
                            suppressMusicAecSwitchCallback = true
                            binding.sectionVoice.swTwoChannelMusicAec.isChecked = false
                            suppressMusicAecSwitchCallback = false
                            Toast.makeText(this, "Không mở được hộp thoại cấp quyền thu âm hệ thống", Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        suppressMusicAecSwitchCallback = true
                        binding.sectionVoice.swTwoChannelMusicAec.isChecked = false
                        suppressMusicAecSwitchCallback = false
                    }
                }
            } else {
                prefs.twoChannelMusicAecEnabled = false
                startService(Intent(this, ObdForegroundService::class.java).setAction(ObdForegroundService.ACTION_STOP_MUSIC_AEC_CAPTURE))
                binding.sectionVoice.tvTwoChannelMusicAecStatus.postDelayed({ updateMusicAecStatusUi() }, 250L)
            }
        }

        binding.sectionVoice.swDpdfNetHeavyEnhancer.setOnCheckedChangeListener { _, isChecked ->
            prefs.dpdfNetHeavyEnhancerEnabled = isChecked
        }
        binding.sectionVoice.swAdaptiveAgc2.setOnCheckedChangeListener { _, isChecked ->
            prefs.adaptiveAgc2Enabled = isChecked
        }
        binding.sectionVoice.swCloudWhisperRescue.setOnCheckedChangeListener { _, isChecked ->
            prefs.cloudWhisperRescueEnabled = isChecked
        }
        binding.sectionVoice.btnCalibrateHomeButton.setOnClickListener {
            com.fadil.obdhud.overlay.HomeButtonCalibratorOverlay.show(this) { _, _ ->
                runOnUiThread { updateHomeButtonCoordsStatusUi() }
            }
        }
        binding.sectionVoice.btnResetHomeButton.setOnClickListener {
            prefs.clearCustomHomeButtonCoords()
            updateHomeButtonCoordsStatusUi()
            Toast.makeText(this, "Đã xóa tọa độ nút Home đã lưu", Toast.LENGTH_SHORT).show()
        }

        binding.sectionVoice.btnTestTts.setOnClickListener {
            previewDirty = true
            persistTtsControls()
            startService(Intent(this, ObdForegroundService::class.java).setAction(ObdForegroundService.ACTION_TEST_TTS))
        }
        binding.sectionVoice.btnTestGreeting.setOnClickListener {
            previewDirty = true
            persistTtsControls()
            val savedDriverName = binding.sectionVoice.etDriverName.text.toString().trim()
        prefs.driverName = savedDriverName
        if (savedDriverName.isNotBlank()) {
            SpeakerVoiceprintStore(this).syncOwnerProfileName(savedDriverName)
        }
            prefs.customGreetingTemplate = binding.sectionVoice.etCustomGreeting.text.toString()
            startService(Intent(this, ObdForegroundService::class.java).setAction(ObdForegroundService.ACTION_TEST_GREETING))
        }

        binding.btnGrantOverlay.setOnClickListener {
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                )
            }.onFailure {
                Toast.makeText(this, "Không mở được màn hình quyền hiển thị nổi trên đầu xe này.", Toast.LENGTH_LONG).show()
            }
        }

        binding.btnGrantAudio.setOnClickListener {
            btPermLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
        }

        binding.sbLedThickness.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                binding.tvLedThicknessLabel.text = "Độ dày viền LED: ${p + 3} dp"
                if (fromUser) scheduleLivePreview()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        binding.sbLedBrightness.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                binding.tvLedBrightnessLabel.text = "Độ sáng tổng LED: ${25 + p * 5}%"
                if (fromUser) scheduleLivePreview()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        fun bindPerModeBright(sb: SeekBar, tv: TextView, label: String) {
            sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, p: Int, fromUser: Boolean) {
                    tv.text = "$label: ${25 + p * 5}%"
                    if (fromUser) scheduleLivePreview()
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        bindPerModeBright(binding.sbLedBrightRgb, binding.tvLedBrightRgbLabel, "Viền RGB 4 cạnh")
        bindPerModeBright(binding.sbLedBrightEq, binding.tvLedBrightEqLabel, "Cột sóng Equalizer")
        bindPerModeBright(binding.sbLedBrightWave, binding.tvLedBrightWaveLabel, "Sóng lụa mờ")
        bindPerModeBright(binding.sbLedBrightAurora, binding.tvLedBrightAuroraLabel, "Cực quang Maybach")
        bindPerModeBright(binding.sbLedBrightComet, binding.tvLedBrightCometLabel, "Tia sao chổi")
        bindPerModeBright(binding.sbLedBrightEngine, binding.tvLedBrightEngineLabel, "Theo vòng tua máy")
        binding.sbLedCycleSec.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                binding.tvLedCycleSecLabel.text = "Chu kỳ tự đổi hiệu ứng: ${10 + p * 5} giây"
                if (fromUser) scheduleLivePreview()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        val ledSelectionListener = CompoundButton.OnCheckedChangeListener { _, _ ->
            updateLedSelectedSummary()
            scheduleLivePreview(immediate = true)
        }
        binding.cbLedRgb.setOnCheckedChangeListener(ledSelectionListener)
        binding.cbLedEq.setOnCheckedChangeListener(ledSelectionListener)
        binding.cbLedWave.setOnCheckedChangeListener(ledSelectionListener)
        binding.cbLedAurora.setOnCheckedChangeListener(ledSelectionListener)
        binding.cbLedComet.setOnCheckedChangeListener(ledSelectionListener)
        binding.cbLedEngine.setOnCheckedChangeListener(ledSelectionListener)
        binding.swEdgeLedCombo.setOnCheckedChangeListener(ledSelectionListener)
        binding.swEdgeLedAutoCycle.setOnCheckedChangeListener(ledSelectionListener)
        binding.swEdgeLedEnabled.setOnCheckedChangeListener { _, _ ->
            scheduleLivePreview(immediate = true)
        }

        binding.spEdgeLedMode.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!edgeLedSpinnerInitialized) {
                    edgeLedSpinnerInitialized = true
                    return
                }
                scheduleLivePreview(immediate = true)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        binding.spHudStyle.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!hudSpinnerInitialized) {
                    hudSpinnerInitialized = true
                    return
                }
                scheduleLivePreview(immediate = true)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        val hudVisualCheckListener = CompoundButton.OnCheckedChangeListener { _, _ ->
            scheduleLivePreview(immediate = true)
        }
        binding.swSimpleBeginnerMode.setOnCheckedChangeListener { _, isChecked ->
            binding.llTechAlertsGroup.visibility = if (isChecked) View.GONE else View.VISIBLE
            binding.btnToggleTechAlerts.text = if (binding.llTechAlertsGroup.visibility == View.VISIBLE) {
                "⚙️ Ẩn cảnh báo kỹ thuật nâng cao ▴"
            } else {
                "⚙️ Tùy chọn cảnh báo kỹ thuật nâng cao ▸"
            }
            scheduleLivePreview(immediate = true)
        }
        binding.swSmartAutoHud.setOnCheckedChangeListener(hudVisualCheckListener)
        binding.swNightDim.setOnCheckedChangeListener(hudVisualCheckListener)
        binding.swOverlayOnTopVietmap.setOnCheckedChangeListener { _, isChecked ->
            if (!isBindingInitialValues && isChecked && !com.fadil.obdhud.service.OxproAccessibilityService.isConnected) {
                Toast.makeText(
                    this,
                    "Đã bật đè lên VietMap Live — hãy bật Dịch vụ Trợ năng OXPRO để đè lên cả bong bóng nổi của VietMap",
                    Toast.LENGTH_LONG
                ).show()
            }
            scheduleLivePreview(immediate = true)
        }
        listOf(
            binding.cbEct,
            binding.cbVolt,
            binding.cbRpm,
            binding.cbSpeed,
            binding.cbLoad,
            binding.cbThrottle,
            binding.cbFuelTrim,
            binding.cbFuelEco,
            binding.cbAltitudeSlope,
            binding.cbCvtOil,
            binding.cbFuelLevel,
            binding.cbCoolingFan,
            binding.cbMiniSpeed,
            binding.cbMiniEct,
            binding.cbMiniVolt,
            binding.cbMiniCvtOil,
            binding.cbMiniFuelLevel,
            binding.cbMiniRpm,
            binding.cbMiniCoolingFan,
            binding.cbMiniLoad,
            binding.cbMiniAltitudeSlope
        ).forEach { it.setOnCheckedChangeListener(hudVisualCheckListener) }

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
                runCatching {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }.onFailure {
                    Toast.makeText(this, "Không mở được mục Tối ưu pin trên đầu xe này.", Toast.LENGTH_SHORT).show()
                }
            }
        }

        binding.sbAlpha.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                binding.tvAlphaLabel.text = "Độ rõ HUD đầy đủ: ${p + 30}%"
                if (fromUser) scheduleLivePreview()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        binding.sbWidgetScale.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                binding.tvWidgetScaleLabel.text = "Kích cỡ khung HUD đầy đủ: ${p + 60}%"
                if (fromUser) scheduleLivePreview()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        binding.sbFontSize.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                binding.tvFontLabel.text = "Cỡ chữ HUD đầy đủ: ${p + 11} sp"
                if (fromUser) scheduleLivePreview()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        binding.sbMiniAlpha.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                binding.tvMiniAlphaLabel.text = "Độ rõ HUD thu nhỏ: ${p + 30}%"
                if (fromUser) scheduleLivePreview()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        binding.sbMiniScale.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                binding.tvMiniScaleLabel.text = "Kích cỡ khung HUD thu nhỏ: ${p + 60}%"
                if (fromUser) scheduleLivePreview()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        binding.sbMiniFontSize.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                binding.tvMiniFontLabel.text = "Cỡ chữ HUD thu nhỏ: ${p + 9} sp"
                if (fromUser) scheduleLivePreview()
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

        binding.btnRunDiagnostics.setOnClickListener {
            binding.btnRunDiagnostics.isEnabled = false
            binding.btnRunDiagnostics.text = "🩺 Đang tự kiểm tra phần cứng & logic..."
            Thread {
                val report = com.fadil.obdhud.diagnostics.RuntimeHealthMonitor.runInAppSelfDiagnostics(this)
                runOnUiThread {
                    binding.btnRunDiagnostics.isEnabled = true
                    binding.btnRunDiagnostics.text = "🩺 Tự kiểm tra hệ thống & Nhật ký lỗi thực tế"
                    AlertDialog.Builder(this)
                        .setTitle("Báo cáo Tự kiểm tra & Lỗi thực tế")
                        .setMessage(report)
                        .setPositiveButton("Gửi lỗi về Gemini") { _, _ ->
                            val sent = com.fadil.obdhud.diagnostics.RuntimeHealthMonitor.reportErrorToGemini(
                                context = this,
                                category = "MANUAL_DIAGNOSTICS",
                                source = "Tự kiểm tra hệ thống trong Cài đặt",
                                detail = report,
                                forceSend = true
                            )
                            if (!sent) {
                                android.widget.Toast.makeText(this, "Chưa có mạng, đã lưu báo lỗi để tự gửi về Gemini khi có 4G/WiFi!", android.widget.Toast.LENGTH_LONG).show()
                            }
                        }
                        .setNeutralButton("Sao chép") { _, _ ->
                            val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                            cm?.setPrimaryClip(android.content.ClipData.newPlainText("FadilDiagnostics", report))
                            android.widget.Toast.makeText(this, "Đã sao chép báo cáo kiểm tra vào bộ nhớ tạm!", android.widget.Toast.LENGTH_SHORT).show()
                        }
                        .setNegativeButton("Xóa log cũ") { _, _ ->
                            com.fadil.obdhud.diagnostics.RuntimeHealthMonitor.clearLogs(this)
                            com.fadil.obdhud.diagnostics.RuntimeHealthMonitor.clearSafeMode(this)
                            android.widget.Toast.makeText(this, "Đã xóa nhật ký lỗi cũ & đặt lại Safe Mode.", android.widget.Toast.LENGTH_SHORT).show()
                        }
                        .show()
                }
            }.start()
        }
        binding.btnSaveSettings.setOnClickListener { saveAllAndNotifyService() }
        binding.cbAutoCheckAccessibility.setOnCheckedChangeListener { _, isChecked -> prefs.autoCheckAccessibilityEnabled = isChecked }
        binding.btnBack.setOnClickListener { finish() }
    }

    private fun refreshCountdownSummary() {
        val dk = DateReminderHelper.formatCountdownLabel("Đăng kiểm", prefs.inspectionDueDate)
        val bh = DateReminderHelper.formatCountdownLabel("BH TNDS", prefs.insuranceDueDate)
        val oilRem = (prefs.oilIntervalKm - (prefs.totalOdoKm - prefs.lastOilChangeKm)).toInt()
        val cvtRem = (prefs.cvtIntervalKm - (prefs.totalOdoKm - prefs.lastCvtChangeKm)).toInt()
        binding.tvCountdownSummary.text = "$dk  |  $bh\nDầu máy còn: ${oilRem} km  •  Dầu CVT còn: ${cvtRem} km"
    }

    private fun stylePermButton(btn: android.widget.Button, granted: Boolean, grantedLabel: String, pendingLabel: String, pendingHex: String = "#334155") {
        btn.text = if (granted) grantedLabel else pendingLabel
        val colorHex = if (granted) "#15803D" else pendingHex
        btn.backgroundTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.parseColor(colorHex))
    }

    private fun updatePermissionStatusTexts() {
        val overlayOk = Settings.canDrawOverlays(this)
        stylePermButton(binding.btnGrantOverlay, overlayOk, "✓ Cửa sổ nổi: ĐÃ CẤP", "○ Cấp quyền Cửa sổ nổi", "#0EA5E9")

        val btOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
        stylePermButton(binding.btnGrantBt, btOk, "✓ Bluetooth / GPS: ĐÃ CẤP", "○ Cấp quyền Bluetooth (Android 10-13+)", "#334155")

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val batteryOk = pm.isIgnoringBatteryOptimizations(packageName)
        stylePermButton(binding.btnIgnoreBattery, batteryOk, "✓ Chống tắt nền: ĐÃ BẬT", "○ Tắt tối ưu pin (Chống kill nền)", "#334155")

        val audioOk = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        stylePermButton(binding.btnGrantAudio, audioOk, "✓ Micro / Nhạc: ĐÃ CẤP", "○ Cấp quyền Micro & Nhạc", "#334155")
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
        previewHandler.removeCallbacks(livePreviewRunnable)
        hasSavedSettings = true
        previewDirty = false
        prefs.connectionMode = when {
            binding.rbBle.isChecked -> ConnectionMode.BLUETOOTH_BLE
            binding.rbUsb.isChecked -> ConnectionMode.USB_SERIAL
            binding.rbWifi.isChecked -> ConnectionMode.WIFI_TCP
            else -> ConnectionMode.BLUETOOTH_SPP
        }
        prefs.wifiHost = binding.etWifiHost.text.toString().ifBlank { "192.168.0.10" }
        prefs.wifiPort = binding.etWifiPort.text.toString().toIntOrNull() ?: 35000
        prefs.obdProtocol = ObdProtocol.entries[binding.spProtocol.selectedItemPosition]
        prefs.pollDelayMs = binding.etPollDelay.text.toString().toLongOrNull() ?: 100L
        prefs.autoStartOnBoot = binding.swAutoBoot.isChecked
        prefs.silentAutoStartHideUi = binding.swSilentAutoStartHideUi.isChecked

        prefs.hudStyle = HudStyle.entries[binding.spHudStyle.selectedItemPosition]
        prefs.simpleBeginnerModeEnabled = binding.swSimpleBeginnerMode.isChecked
        prefs.smartAutoHudEnabled = binding.swSmartAutoHud.isChecked
        prefs.nightDimmingEnabled = binding.swNightDim.isChecked
        prefs.overlayOnTopOfVietmapEnabled = binding.swOverlayOnTopVietmap.isChecked
        prefs.overlayAlphaPercent = binding.sbAlpha.progress + 30
        prefs.widgetScalePercent = (binding.sbWidgetScale.progress + 60).coerceIn(60, 480)
        prefs.overlayFontSp = (binding.sbFontSize.progress + 11).coerceIn(11, 72)
        prefs.showEct = binding.cbEct.isChecked
        prefs.showVoltage = binding.cbVolt.isChecked
        prefs.showRpm = binding.cbRpm.isChecked
        prefs.showSpeed = binding.cbSpeed.isChecked
        prefs.showLoad = binding.cbLoad.isChecked
        prefs.showThrottle = binding.cbThrottle.isChecked
        prefs.showFuelTrim = binding.cbFuelTrim.isChecked
        prefs.showFuelEco = binding.cbFuelEco.isChecked
        prefs.showAltitudeSlope = binding.cbAltitudeSlope.isChecked
        prefs.showCvtOil = binding.cbCvtOil.isChecked
        prefs.showFuelLevel = binding.cbFuelLevel.isChecked
        prefs.showCoolingFan = binding.cbCoolingFan.isChecked
        prefs.miniOverlayAlphaPercent = binding.sbMiniAlpha.progress + 30
        prefs.miniWidgetScalePercent = (binding.sbMiniScale.progress + 60).coerceIn(60, 480)
        prefs.miniOverlayFontSp = (binding.sbMiniFontSize.progress + 9).coerceIn(9, 72)
        prefs.miniShowSpeed = binding.cbMiniSpeed.isChecked
        prefs.miniShowEct = binding.cbMiniEct.isChecked
        prefs.miniShowVoltage = binding.cbMiniVolt.isChecked
        prefs.miniShowCvtOil = binding.cbMiniCvtOil.isChecked
        prefs.miniShowFuelLevel = binding.cbMiniFuelLevel.isChecked
        prefs.miniShowRpm = binding.cbMiniRpm.isChecked
        prefs.miniShowCoolingFan = binding.cbMiniCoolingFan.isChecked
        prefs.miniShowLoad = binding.cbMiniLoad.isChecked
        prefs.miniShowAltitudeSlope = binding.cbMiniAltitudeSlope.isChecked
        prefs.edgeLedEnabled = binding.swEdgeLedEnabled.isChecked
        prefs.edgeLedMode = EdgeLedMode.entries[binding.spEdgeLedMode.selectedItemPosition]
        prefs.edgeLedThicknessDp = binding.sbLedThickness.progress + 3
        prefs.edgeLedBrightnessPct = 25 + binding.sbLedBrightness.progress * 5
        prefs.edgeLedBrightRgbPct = 25 + binding.sbLedBrightRgb.progress * 5
        prefs.edgeLedBrightEqPct = 25 + binding.sbLedBrightEq.progress * 5
        prefs.edgeLedBrightWavePct = 25 + binding.sbLedBrightWave.progress * 5
        prefs.edgeLedBrightAuroraPct = 25 + binding.sbLedBrightAurora.progress * 5
        prefs.edgeLedBrightCometPct = 25 + binding.sbLedBrightComet.progress * 5
        prefs.edgeLedBrightEnginePct = 25 + binding.sbLedBrightEngine.progress * 5
        prefs.edgeLedAutoCycle = binding.swEdgeLedAutoCycle.isChecked
        prefs.edgeLedComboEnabled = binding.swEdgeLedCombo.isChecked
        prefs.edgeLedAutoCycleSec = 10 + binding.sbLedCycleSec.progress * 5
        val pickedModes = mutableListOf<EdgeLedMode>()
        if (binding.cbLedRgb.isChecked) pickedModes.add(EdgeLedMode.MUSIC_REACTIVE)
        if (binding.cbLedEq.isChecked) pickedModes.add(EdgeLedMode.MUSIC_EQ_OVERLAY)
        if (binding.cbLedWave.isChecked) pickedModes.add(EdgeLedMode.MUSIC_WAVE_OVERLAY)
        if (binding.cbLedAurora.isChecked) pickedModes.add(EdgeLedMode.VIP_AURORA_PULSE)
        if (binding.cbLedComet.isChecked) pickedModes.add(EdgeLedMode.VIP_STROBE_BEAM)
        if (binding.cbLedEngine.isChecked) pickedModes.add(EdgeLedMode.ENGINE_AMBIENT)
        if (pickedModes.isNotEmpty()) prefs.edgeLedSelectedModes = pickedModes

        prefs.ttsEnabled = binding.sectionVoice.swTtsEnabled.isChecked
        persistTtsControls()
        prefs.warmupAlertEnabled = binding.swWarmupAlert.isChecked
        prefs.rapidHeatAlertEnabled = binding.swRapidHeat.isChecked
        prefs.startupGreetingEnabled = binding.sectionVoice.swStartupGreeting.isChecked
        prefs.driverName = binding.sectionVoice.etDriverName.text.toString()
        prefs.startupGreetingDelaySec = (binding.sectionVoice.etGreetingDelaySec.text.toString().toIntOrNull() ?: 5).coerceIn(0, 30)
        prefs.customGreetingTemplate = binding.sectionVoice.etCustomGreeting.text.toString()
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
        prefs.companionModeEnabled = binding.sectionVoice.swCompanionMode.isChecked
        prefs.ambientMicWatchEnabled = binding.sectionVoice.swAmbientMicWatch.isChecked
        prefs.alwaysOnVoiceEnabled = binding.sectionVoice.swAlwaysOnVoice.isChecked
        prefs.farFieldCabinMicEnabled = binding.sectionVoice.swFarFieldCabinMic.isChecked
        prefs.micSensitivityPercent = (50 + binding.sectionVoice.sbMicSensitivity.progress * 10).coerceIn(50, 350)
        prefs.autoLearnNewVoices = binding.sectionVoice.swAutoLearnVoices.isChecked
        prefs.onlyReplyNamedVoices = binding.sectionVoice.swOnlyReplyNamedVoices.isChecked
        prefs.wakeWordOnlyMode = binding.sectionVoice.swWakeWordOnly.isChecked
        prefs.customWakeWordsCsv = binding.sectionVoice.etCustomWakeWords.text?.toString().orEmpty()
        prefs.geminiApiKey = binding.sectionVoice.etGeminiApiKey.text?.toString().orEmpty()
        prefs.geminiLiveEnabled = binding.sectionVoice.swGeminiLiveEnabled.isChecked
        prefs.curiousStrangerNamingEnabled = binding.sectionVoice.swCuriousStrangerNaming.isChecked
        prefs.bargeInPriorityListenEnabled = binding.sectionVoice.swBargeInListen.isChecked
        prefs.speedAutoVolumeEnabled = binding.swSpeedAutoVolume.isChecked
        prefs.contextAutoMusicEnabled = binding.sectionVoice.swContextAutoMusic.isChecked
        prefs.cabinCareSoundEnabled = binding.swCabinCareSound.isChecked
        prefs.autoNightMoodEnabled = binding.swAutoNightMood.isChecked
        prefs.reverseAutoHideEnabled = binding.swReverseAutoHide.isChecked
        prefs.cooldownAssistEnabled = binding.swCooldownAssist.isChecked
        prefs.idlingAlertEnabled = binding.swIdlingAlert.isChecked
        prefs.idlingAlertMinutes = binding.etIdlingMin.text.toString().toIntOrNull() ?: 5
        prefs.autoSkipYouTubeAdsEnabled = binding.swAutoSkipYtAds.isChecked
        val ytModesSave = listOf("AUTO", "SMARTTUBE", "REVANCED", "YOUTUBE", "NEWPIPE")
        prefs.preferredYouTubeApp = ytModesSave.getOrElse(binding.sectionVoice.spPreferredYouTubeApp.selectedItemPosition) { "AUTO" }
        val navModesSave = listOf("VIETMAP_LIVE", "GOOGLE_MAPS", "VIETMAP_S2", "GOFA", "NAVITEL", "AUTO")
        prefs.preferredNavApp = navModesSave.getOrElse(binding.sectionVoice.spPreferredNavApp.selectedItemPosition) { "VIETMAP_LIVE" }
        prefs.useFrozenZingHiddenPlayer = binding.sectionVoice.swZingHiddenBgMode.isChecked
        prefs.overspeedAlertEnabled = binding.swOverspeedAlert.isChecked
        prefs.overspeedLimitKmh = (binding.etOverspeedLimit.text.toString().toIntOrNull() ?: 80).coerceIn(30, 140)
        prefs.headlightReminderEnabled = binding.swHeadlightReminder.isChecked
        prefs.exitReminderEnabled = binding.swExitReminder.isChecked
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
        prefs.voltAccMin = binding.etVoltAcc.text.toString().toFloatOrNull() ?: 11.4f
        prefs.alertCooldownSec = binding.etCooldown.text.toString().toIntOrNull() ?: 45
        prefs.ectHysteresisC = binding.etHyst.text.toString().toIntOrNull() ?: 3


        prefs.autoDownloadUpdate = binding.swAutoDownloadUpdate.isChecked
        prefs.autoCheckAccessibilityEnabled = binding.cbAutoCheckAccessibility.isChecked

        startService(
            Intent(this, ObdForegroundService::class.java)
                .setAction(ObdForegroundService.ACTION_REFRESH_PREFS)
        )
        startService(
            Intent(this, ObdForegroundService::class.java)
                .setAction(ObdForegroundService.ACTION_RECONNECT)
        )
        Toast.makeText(this, "✅ Đã lưu cài đặt và áp dụng ngay", Toast.LENGTH_SHORT).show()
    }

    private fun updateConnectionModeHint() {
        binding.tvSelectedBt.text = when {
            binding.rbUsb.isChecked -> "🔌 Cắm cáp OBD2 USB OTG (FTDI / CH340 / CP2102) — tự nhận khi Lưu"
            binding.rbWifi.isChecked -> "📶 Dùng Wi-Fi ELM327 (${binding.etWifiHost.text.toString().ifBlank { prefs.wifiHost }}:${binding.etWifiPort.text.toString().ifBlank { prefs.wifiPort.toString() }})"
            prefs.btDeviceAddress.isNotBlank() -> {
                val modeTag = if (binding.rbBle.isChecked) "BLE 4.0" else "BT SPP"
                "[$modeTag] ${prefs.btDeviceName} (${prefs.btDeviceAddress})"
            }
            binding.rbBle.isChecked -> "Chưa chọn dongle BLE 4.0 (Vgate iCar Pro BLE / Veepeak / OBDLink CX)"
            else -> "Chưa chọn dongle ELM327"
        }
        val needBtPicker = binding.rbBluetooth.isChecked || binding.rbBle.isChecked
        binding.btnPickBtDevice.isEnabled = needBtPicker
        binding.btnPickBtDevice.alpha = if (needBtPicker) 1.0f else 0.5f
    }

    private fun notifyServiceReloadVoiceModels() {
        if (!ObdForegroundService.isRunning) return
        runCatching {
            startService(
                Intent(this, ObdForegroundService::class.java)
                    .setAction(ObdForegroundService.ACTION_RELOAD_VOICE_MODELS)
            )
        }
    }

    private fun renderVoiceAiModelStatus(st: VoiceModelDownloader.ModelStatus) {
        val asrLabel = when {
            st.asr68mReady -> "✅ Zipformer 68M (70.000h)"
            st.asrReady -> "⚠️ Bản cũ 30M (chưa lên 68M)"
            else -> "❌ Chưa tải nhận diện giọng"
        }
        val gtcrnLabel = if (st.gtcrnReady) "✅ GTCRN" else "❌ GTCRN"
        val dpdfLabel = when { st.dpdfNet8Ready -> "✅ DPDFNet8"; st.dpdfNet4Ready -> "✅ DPDFNet4"; else -> "❌ DPDFNet8" }
        val vadLabel = if (st.sileroReady) "✅ VAD" else "❌ VAD"
        val camLabel = if (st.camPlusReady) "✅ CAM++" else "❌ CAM++"
        val detail = when {
            st.downloading && st.progressText.isNotBlank() -> "⏳ ${st.progressText}"
            st.allReady -> if (st.dpdfNet8Ready || st.dpdfNet4Ready) "✅ AI Giọng nói: Zipformer 68M • GTCRN • ${if (st.dpdfNet8Ready) "DPDFNet8" else "DPDFNet4"} • VAD • CAM++" else "✅ AI Giọng nói: Bộ 4 AI siêu nhanh (Zipformer 68M • GTCRN • VAD • CAM++)"
            st.lastError.isNotBlank() -> "🧠 AI Giọng nói: $asrLabel • $dpdfLabel • $gtcrnLabel • $vadLabel • $camLabel\n⚠️ ${st.lastError}"
            else -> "🧠 AI Giọng nói: $asrLabel • $dpdfLabel • $gtcrnLabel • $vadLabel • $camLabel"
        }
        binding.sectionVoice.tvVoiceAiModelStatus.text = detail
        binding.sectionVoice.tvVoiceAiModelStatus.setTextColor(
            if (st.allReady && !st.downloading) android.graphics.Color.parseColor("#4ADE80")
            else android.graphics.Color.parseColor("#E2E8F0")
        )
        if (st.allReady && !st.downloading) {
            // Đã nâng cấp đầy đủ bản mới nhất -> ẩn hẳn nút nâng cấp để giao diện gọn gàng
            binding.sectionVoice.btnDownloadVoiceAi.visibility = android.view.View.GONE
        } else {
            binding.sectionVoice.btnDownloadVoiceAi.visibility = android.view.View.VISIBLE
            binding.sectionVoice.btnDownloadVoiceAi.isEnabled = !st.downloading
            binding.sectionVoice.btnDownloadVoiceAi.text = when {
                st.downloading -> "⏳ Đang tải..."
                st.asr68mReady && st.sileroReady && st.camPlusReady && !st.gtcrnReady -> "⬇️ Tải AI khử ồn GTCRN"
                st.asr68mReady -> "⬇️ Tải GTCRN/VAD/CAM++"
                st.asrReady -> "⬆️ Nâng lên 68M"
                else -> "⬇️ Tải AI 68M"
            }
        }
    }

    private fun getConfiguredOwnerName(): String {
        val raw = binding.sectionVoice.etDriverName.text?.toString()?.trim().orEmpty().ifBlank { prefs.driverName.trim() }
        return if (raw.isBlank() || raw.equals("quý khách", ignoreCase = true)) "Ông chủ" else raw
    }

    private fun showSetOwnerNameDialog(store: SpeakerVoiceprintStore, onDone: () -> Unit) {
        val curName = getConfiguredOwnerName()
        val input = android.widget.EditText(this).apply {
            setText(if (curName.equals("Ông chủ", ignoreCase = true)) "" else curName)
            hint = "Nhập tên Chủ xe (VD: Anh Tú, Chị Lan...)"
        }
        AlertDialog.Builder(this)
            .setTitle("👑 Đặt tên Chủ xe cố định")
            .setMessage("Tên này dùng cho lời chào và tự động đổi tên + gộp mẫu bất cứ khi nào bạn gán một giọng nói vào Chủ xe:")
            .setView(input)
            .setPositiveButton("Lưu tên Chủ xe") { _, _ ->
                val newName = input.text.toString().trim()
                if (newName.isNotBlank()) {
                    prefs.driverName = newName
                    binding.sectionVoice.etDriverName.setText(newName)
                    store.syncOwnerProfileName(newName)
                    Toast.makeText(this, "✅ Đã đặt tên Chủ xe: $newName", Toast.LENGTH_SHORT).show()
                }
                onDone()
            }
            .setNegativeButton("Hủy") { _, _ -> onDone() }
            .show()
    }

    private fun showVoiceProfileManagerDialog() {
        val store = SpeakerVoiceprintStore(this)
        val profiles = store.loadProfiles()
        val ownerName = getConfiguredOwnerName()
        val aiStatus = VoiceModelDownloader.refreshStatus(this)
        val aiBadge = when {
            aiStatus.allReady -> "✅ AI 68M mới nhất"
            aiStatus.asr68mReady -> "🧠 AI 68M"
            aiStatus.asrReady && aiStatus.voiceIdReady -> "🧠 AI 30M"
            aiStatus.voiceIdReady -> "🧠 CAM++"
            else -> "⚡ DSP"
        }

        val quickActions = listOf(
            "👑 Đặt tên Chủ xe (hiện tại: $ownerName)",
            "🎯 Bộ thu mẫu Chủ xe chuẩn chỉ (5 môi trường tiếng ồn)",
            "⚡ Lưu nhanh thêm mẫu vào giọng sẵn có"
        )
        val profileLabels = profiles.map { p ->
            val ownerTag = if (p.isOwner) "👑 CHỦ XE • " else ""
            val tag = if (p.isNamed) "✅" else "🆕 CHỜ XÁC NHẬN"
            val modelTag = if (p.isNeural) "AI 192D" else "DSP 24D"
            val replyTag = if (p.allowReply) "Trả lời: BẬT" else "🚫 ĐANG BỎ QUA"
            val hasClip = p.audioClipPath.isNotBlank() && java.io.File(p.audioClipPath).exists()
            val clipTag = if (hasClip) " • 🔊 Có ghi âm" else ""
            val quotePreview = p.sampleTranscript.trim().take(68).let { q ->
                if (q.isNotBlank()) "\n💬 “$q${if (p.sampleTranscript.length > 68) "…" else ""}”" else ""
            }
            "$ownerTag$tag ${p.name} • $modelTag (${p.embeddings.size} mẫu) • ${SpeakerVoiceprintEngine.describePitchVi(p.pitchHz)} • $replyTag$clipTag$quotePreview"
        }
        val allItems = (quickActions + profileLabels).toTypedArray()

        val builder = AlertDialog.Builder(this)
            .setTitle("🎙️ Chủ xe & mẫu giọng (${profiles.size}/12) • $aiBadge")
            .setItems(allItems) { _, which ->
                when (which) {
                    0 -> showSetOwnerNameDialog(store) { showVoiceProfileManagerDialog() }
                    1 -> showVoiceCalibrationStudioDialog(preselectedTargetId = store.getOwnerProfile()?.id)
                    2 -> showVoiceCalibrationStudioDialog(preselectedTargetId = null, preferExistingPicker = true)
                    else -> {
                        val pIdx = which - quickActions.size
                        if (pIdx in profiles.indices) {
                            showSingleVoiceProfileActionDialog(store, profiles[pIdx])
                        }
                    }
                }
            }
            .setNegativeButton("Đóng", null)

        if (!aiStatus.allReady) {
            val btnLabel = when {
                aiStatus.asr68mReady && aiStatus.sileroReady && aiStatus.camPlusReady && !aiStatus.gtcrnReady -> "⬇️ Tải AI khử ồn GTCRN"
                aiStatus.asr68mReady -> "⬇️ Tải GTCRN/VAD/CAM++"
                aiStatus.asrReady -> "⬆️ Nâng cấp AI 68M"
                else -> "⬇️ Tải AI 68M"
            }
            builder.setNeutralButton(btnLabel) { _, _ ->
                Toast.makeText(this, "Đang tải ngầm gói AI ONNX mới nhất...", Toast.LENGTH_LONG).show()
                VoiceModelDownloader.ensureModelsAsync(this, lifecycleScope) {
                    notifyServiceReloadVoiceModels()
                    runOnUiThread {
                        val refreshed = VoiceModelDownloader.refreshStatus(this)
                        renderVoiceAiModelStatus(refreshed)
                        if (refreshed.allReady) {
                            Toast.makeText(this, "✅ Đã cập nhật bộ 4 AI mới nhất (Zipformer 68M • GTCRN • VAD • CAM++)!", Toast.LENGTH_LONG).show()
                        } else if (refreshed.lastError.isNotBlank()) {
                            Toast.makeText(this, "⚠️ ${refreshed.lastError}", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }
        builder.show()
    }

    private fun showSingleVoiceProfileActionDialog(
        store: SpeakerVoiceprintStore,
        profile: SpeakerVoiceprintStore.VoiceProfile
    ) {
        val ownerName = getConfiguredOwnerName()
        val clipFile = profile.audioClipPath.takeIf { it.isNotBlank() }?.let { java.io.File(it) }
        val hasClip = clipFile != null && clipFile.exists() && clipFile.length() > 44L
        val clipDurText = if (hasClip && clipFile != null) {
            String.format(java.util.Locale.US, "%.1fs", SpeakerVoiceprintEngine.getPreviewDurationSec(clipFile))
        } else {
            ""
        }
        val playLabel = if (hasClip) "🔊 Nghe lại đoạn ghi âm ngắn ($clipDurText)" else "🔇 Chưa có đoạn ghi âm ngắn"
        val toggleLabel = if (profile.allowReply) "🚫 Bỏ qua giọng này (nghe thấy sẽ lờ đi)" else "🔊 Bỏ chặn — Cho phép nghe lại giọng này"
        val ownerLabel = if (profile.isOwner) {
            "👑 Đang là Chủ xe ($ownerName)"
        } else {
            "👑 Gán vào Chủ xe (tự đổi tên thành «$ownerName» & gộp mẫu)"
        }

        AlertDialog.Builder(this)
            .setTitle("${if (profile.isOwner) "👑 " else ""}${profile.name} (${profile.embeddings.size} mẫu)")
            .setItems(
                arrayOf(
                    playLabel,
                    "✏️ Xác nhận / Đặt tên người này (trùng tên sẽ tự gộp)",
                    ownerLabel,
                    "🔗 Gộp mẫu này vào một giọng sẵn có khác...",
                    "🎯 Thu thêm mẫu (chọn tiếng ồn / trọn bộ 5 bước)",
                    "🧠 Xem trí nhớ & phong cách nói của người này",
                    toggleLabel,
                    "🗑️ Xóa mẫu giọng này"
                )
            ) { _, idx ->
                when (idx) {
                    0 -> {
                        if (hasClip && clipFile != null) {
                            Toast.makeText(this, "🔊 Đang phát đoạn ghi âm ngắn của ${profile.name}...", Toast.LENGTH_SHORT).show()
                            SpeakerVoiceprintEngine.playPreviewWavAsync(clipFile)
                        } else {
                            Toast.makeText(this, "Chưa có đoạn ghi âm cho giọng này.", Toast.LENGTH_SHORT).show()
                        }
                        showSingleVoiceProfileActionDialog(store, profile)
                    }
                    1 -> {
                        showRenameWithTranscriptAndAudioDialog(store, profile, clipFile, hasClip, clipDurText)
                    }
                    2 -> {
                        store.setOwner(profile.id, ownerName)
                        Toast.makeText(this, "👑 Đã gán vào Chủ xe «$ownerName» và tự gộp các mẫu cùng tên!", Toast.LENGTH_LONG).show()
                        showVoiceProfileManagerDialog()
                    }
                    3 -> {
                        showMergeIntoExistingDialog(store, profile)
                    }
                    4 -> {
                        showVoiceCalibrationStudioDialog(preselectedTargetId = profile.id)
                    }
                    5 -> {
                        val memProfile = com.fadil.obdhud.assistant.CompanionMemoryStore(this).getSpeakerMemoryProfile(profile.name)
                        val msg = if (memProfile != null) {
                            val entriesText = if (memProfile.entries.isNotEmpty()) {
                                memProfile.entries.takeLast(10).reversed().joinToString("\n• ", prefix = "• ") { it.text }
                            } else {
                                "Chưa có kỷ niệm cụ thể nào được lưu."
                            }
                            "Phong cách nói: ${memProfile.speakingStyle}\nSố lượt trò chuyện: ${memProfile.interactionCount}\nTổng ký ức đã lưu: ${memProfile.entries.size}/200\n\nKý ức gần đây:\n$entriesText"
                        } else {
                            "Chưa có dữ liệu trí nhớ riêng cho ${profile.name}."
                        }
                        AlertDialog.Builder(this)
                            .setTitle("🧠 Trí nhớ riêng về ${profile.name}")
                            .setMessage(msg)
                            .setPositiveButton("Đóng") { _, _ -> showSingleVoiceProfileActionDialog(store, profile) }
                            .show()
                    }
                    6 -> {
                        store.setAllowReply(profile.id, !profile.allowReply)
                        val nowIgnored = profile.allowReply
                        val toastMsg = if (nowIgnored) {
                            "🚫 Đã đặt BỎ QUA cho ${profile.name} — sau này nghe thấy sẽ lờ đi hoàn toàn!"
                        } else {
                            "🔊 Đã bỏ chặn — cho phép nghe lại ${profile.name}!"
                        }
                        Toast.makeText(this, toastMsg, Toast.LENGTH_SHORT).show()
                        showVoiceProfileManagerDialog()
                    }
                    7 -> {
                        SpeakerVoiceprintEngine.stopPreviewPlayback()
                        store.deleteProfile(profile.id)
                        Toast.makeText(this, "Đã xóa ${profile.name}", Toast.LENGTH_SHORT).show()
                        showVoiceProfileManagerDialog()
                    }
                }
            }
            .setNegativeButton("Quay lại") { _, _ ->
                SpeakerVoiceprintEngine.stopPreviewPlayback()
                showVoiceProfileManagerDialog()
            }
            .show()
    }

    private fun showMergeIntoExistingDialog(
        store: SpeakerVoiceprintStore,
        source: SpeakerVoiceprintStore.VoiceProfile
    ) {
        val others = store.loadProfiles().filter { it.id != source.id }
        if (others.isEmpty()) {
            Toast.makeText(this, "Chưa có hồ sơ giọng nói nào khác để gộp vào.", Toast.LENGTH_SHORT).show()
            showSingleVoiceProfileActionDialog(store, source)
            return
        }
        val labels = others.map { p ->
            "${if (p.isOwner) "👑 " else ""}${p.name} (${p.embeddings.size} mẫu)"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("🔗 Gộp «${source.name}» vào người nào?")
            .setItems(labels) { _, which ->
                val target = others[which]
                val merged = store.mergeProfiles(source.id, target.id)
                Toast.makeText(
                    this,
                    "✅ Đã gộp toàn bộ mẫu vào ${merged?.name ?: target.name} (tổng ${merged?.embeddings?.size ?: target.embeddings.size} mẫu)!",
                    Toast.LENGTH_LONG
                ).show()
                showVoiceProfileManagerDialog()
            }
            .setNegativeButton("Hủy") { _, _ -> showSingleVoiceProfileActionDialog(store, source) }
            .show()
    }

    private fun showRenameWithTranscriptAndAudioDialog(
        store: SpeakerVoiceprintStore,
        profile: SpeakerVoiceprintStore.VoiceProfile,
        clipFile: java.io.File?,
        hasClip: Boolean,
        clipDurText: String
    ) {
        val transcriptText = profile.sampleTranscript.trim().ifBlank {
            "(Chưa có đoạn thoại dài ghi nhận — hãy bấm Nghe lại giọng hoặc thu mẫu để phân biệt)"
        }
        val input = android.widget.EditText(this).apply {
            setText(if (profile.isNamed) profile.name else "")
            hint = "Nhập tên để xác nhận (trùng tên sẽ tự gộp mẫu)"
        }
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            val pad = (18 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            val tvTranscript = android.widget.TextView(this@SettingsActivity).apply {
                text = "📝 Đoạn thoại đã ghi nhận:\n“$transcriptText”\n\n${SpeakerVoiceprintEngine.describePitchVi(profile.pitchHz)} • ${profile.embeddings.size} mẫu giọng"
                textSize = 14f
                setPadding(0, 0, 0, pad / 2)
            }
            addView(tvTranscript)
            addView(input)
        }

        val dlg = AlertDialog.Builder(this)
            .setTitle("✏️ Xác nhận tên người nói")
            .setView(container)
            .setPositiveButton("Lưu tên") { _, _ ->
                SpeakerVoiceprintEngine.stopPreviewPlayback()
                val newName = input.text.toString().trim()
                if (newName.isNotBlank()) {
                    store.renameProfile(profile.id, newName)
                    if (profile.isOwner || store.getOwnerProfile()?.name.equals(newName, ignoreCase = true)) {
                        prefs.driverName = newName
                        binding.sectionVoice.etDriverName.setText(newName)
                    }
                    Toast.makeText(this, "✅ Đã lưu tên (và tự gộp nếu trùng người): $newName", Toast.LENGTH_SHORT).show()
                }
                showVoiceProfileManagerDialog()
            }
            .setNegativeButton("Hủy") { _, _ ->
                SpeakerVoiceprintEngine.stopPreviewPlayback()
            }
            .apply {
                if (hasClip && clipFile != null) {
                    setNeutralButton("🔊 Nghe lại ($clipDurText)", null)
                }
            }
            .create()

        dlg.setOnShowListener {
            if (hasClip && clipFile != null) {
                dlg.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
                    Toast.makeText(this, "🔊 Đang phát đoạn ghi âm ngắn...", Toast.LENGTH_SHORT).show()
                    SpeakerVoiceprintEngine.playPreviewWavAsync(clipFile)
                }
            }
        }
        dlg.show()
    }

    /**
     * Bộ thu mẫu nhận diện Chủ xe & người thân chuẩn chỉ:
     * - Cho phép đặt tên Chủ xe cố định.
     * - Cho phép chọn nhanh lưu/gộp vào Chủ xe, giọng sẵn có hoặc tạo người mới.
     * - Tự phát giả lập đủ 5 môi trường tiếng ồn trong xe kèm câu mẫu để AI học chuẩn xác.
     */
    private fun showVoiceCalibrationStudioDialog(
        preselectedTargetId: String? = null,
        preferExistingPicker: Boolean = false
    ) {
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "Vui lòng cấp quyền Micro trước khi thu mẫu giọng nói.", Toast.LENGTH_LONG).show()
            return
        }
        val store = SpeakerVoiceprintStore(this)
        val profiles = store.loadProfiles()
        val ownerProfile = store.getOwnerProfile()
        val ownerName = getConfiguredOwnerName()

        // Danh sách lựa chọn nhanh nơi lưu mẫu
        data class TargetOption(val id: String?, val label: String, val isOwnerSlot: Boolean, val isCreateNew: Boolean)
        val targetOptions = mutableListOf<TargetOption>()
        if (ownerProfile != null) {
            targetOptions.add(TargetOption(ownerProfile.id, "👑 Gộp vào Chủ xe: ${ownerProfile.name} (${ownerProfile.embeddings.size} mẫu)", true, false))
        } else {
            targetOptions.add(TargetOption(null, "👑 Tạo mới & đặt làm Chủ xe ($ownerName)", true, false))
        }
        for (p in profiles) {
            if (p.id == ownerProfile?.id) continue
            targetOptions.add(TargetOption(p.id, "➕ Gộp vào giọng sẵn có: ${p.name} (${p.embeddings.size} mẫu)", false, false))
        }
        targetOptions.add(TargetOption(null, "🆕 Tạo hồ sơ người mới...", false, true))

        val pad = (16 * resources.displayMetrics.density).toInt()
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }

        val tvOwner = android.widget.TextView(this).apply {
            text = "👑 Tên Chủ xe cố định:"
            textSize = 13f
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        val etOwnerName = android.widget.EditText(this).apply {
            setText(ownerName)
            hint = "VD: Anh Tú"
        }
        val tvTarget = android.widget.TextView(this).apply {
            text = "⚡ Chọn nhanh nơi lưu & gộp mẫu:"
            textSize = 13f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(0, pad / 2, 0, 0)
        }
        val spTarget = android.widget.Spinner(this).apply {
            adapter = ArrayAdapter(
                this@SettingsActivity,
                android.R.layout.simple_spinner_dropdown_item,
                targetOptions.map { it.label }
            )
        }
        val etNewPersonName = android.widget.EditText(this).apply {
            hint = "Nhập tên người mới (VD: Vợ yêu, Bạn Nam...)"
            visibility = View.GONE
        }

        val scenarios = CabinNoiseSimulator.NoiseScenario.entries
        val modeLabels = listOf("⭐ Trọn bộ 5 môi trường tiếng ồn chuẩn chỉ (Khuyên dùng)") + scenarios.map { it.title }
        val tvMode = android.widget.TextView(this).apply {
            text = "🔊 Môi trường tiếng ồn giả lập khi thu:"
            textSize = 13f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(0, pad / 2, 0, 0)
        }
        val spMode = android.widget.Spinner(this).apply {
            adapter = ArrayAdapter(this@SettingsActivity, android.R.layout.simple_spinner_dropdown_item, modeLabels)
        }
        val tvNote = android.widget.TextView(this).apply {
            text = "💡 Trong lúc thu, loa xe sẽ phát tiếng ồn giả lập nhẹ (động cơ, quạt gió, lốp đường, nhạc nền) kèm câu mẫu để bạn đọc theo. Toàn bộ mẫu cùng 1 người sẽ tự động gộp chung vào 1 hồ sơ."
            textSize = 12f
            setPadding(0, pad / 2, 0, 0)
        }

        val preIdx = when {
            preselectedTargetId != null -> targetOptions.indexOfFirst { it.id == preselectedTargetId }.takeIf { it >= 0 } ?: 0
            preferExistingPicker && targetOptions.size > 2 -> 1
            else -> 0
        }
        spTarget.setSelection(preIdx)
        spTarget.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                val opt = targetOptions.getOrNull(pos)
                etNewPersonName.visibility = if (opt?.isCreateNew == true) View.VISIBLE else View.GONE
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        container.addView(tvOwner)
        container.addView(etOwnerName)
        container.addView(tvTarget)
        container.addView(spTarget)
        container.addView(etNewPersonName)
        container.addView(tvMode)
        container.addView(spMode)
        container.addView(tvNote)

        AlertDialog.Builder(this)
            .setTitle("🎯 Bộ nhận diện Chủ xe & Thu mẫu chuẩn chỉ")
            .setView(container)
            .setPositiveButton("🎙️ Bắt đầu thu mẫu") { _, _ ->
                val typedOwner = etOwnerName.text.toString().trim().ifBlank { ownerName }
                if (typedOwner.isNotBlank() && !typedOwner.equals("quý khách", ignoreCase = true)) {
                    prefs.driverName = typedOwner
                    binding.sectionVoice.etDriverName.setText(typedOwner)
                    store.syncOwnerProfileName(typedOwner)
                }
                val chosenOpt = targetOptions.getOrElse(spTarget.selectedItemPosition) { targetOptions[0] }
                val targetName = when {
                    chosenOpt.isCreateNew -> etNewPersonName.text.toString().trim().ifBlank { "Người thân" }
                    chosenOpt.isOwnerSlot -> typedOwner
                    else -> profiles.firstOrNull { it.id == chosenOpt.id }?.name ?: typedOwner
                }
                val selectedScenarios = if (spMode.selectedItemPosition == 0) {
                    scenarios
                } else {
                    listOf(scenarios[(spMode.selectedItemPosition - 1).coerceIn(0, scenarios.lastIndex)])
                }
                runVoiceCalibrationSequence(
                    targetId = chosenOpt.id,
                    targetName = targetName,
                    makeOwner = chosenOpt.isOwnerSlot,
                    scenarios = selectedScenarios
                )
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private fun runVoiceCalibrationSequence(
        targetId: String?,
        targetName: String,
        makeOwner: Boolean,
        scenarios: List<CabinNoiseSimulator.NoiseScenario>
    ) {
        startService(Intent(this, ObdForegroundService::class.java).setAction(ObdForegroundService.ACTION_PAUSE_VOICE_WATCH))
        val progressDialog = AlertDialog.Builder(this)
            .setTitle("🎙️ Đang thu mẫu cho ${if (makeOwner) "👑 " else ""}$targetName...")
            .setMessage("Chuẩn bị thu âm...")
            .setCancelable(false)
            .show()

        lifecycleScope.launch {
            val collected = mutableListOf<SpeakerVoiceprintEngine.VoiceprintSample>()
            val collectedTranscripts = mutableListOf<String>()
            try {
                for ((idx, sc) in scenarios.withIndex()) {
                    progressDialog.setTitle("🎙️ Bước ${idx + 1}/${scenarios.size} • ${sc.shortLabel}")
                    progressDialog.setMessage(
                        "🔊 Môi trường: ${sc.title}\n\n" +
                            "🗣️ Hãy đọc to/rõ câu mẫu sau:\n“${sc.sampleSentence}”\n\n" +
                            "💡 ${sc.tip}\n\n⏳ Đang chuẩn bị tiếng ồn giả lập..."
                    )
                    withContext(Dispatchers.IO) {
                        CabinNoiseSimulator.start(sc)
                        try { Thread.sleep(650L) } catch (_: InterruptedException) {}
                    }
                    progressDialog.setMessage(
                        "🔊 Môi trường: ${sc.title}\n\n" +
                            "🔴 ĐANG THU ÂM (3 giây) — ĐỌC NGAY:\n“${sc.sampleSentence}”\n\n" +
                            "💡 ${sc.tip}"
                    )
                    val sample = withContext(Dispatchers.IO) {
                        try {
                            SpeakerVoiceprintEngine.recordSampleBlocking(this@SettingsActivity, 3000L)
                        } finally {
                            CabinNoiseSimulator.stop()
                        }
                    }
                    if (sample != null) {
                        collected.add(sample)
                        collectedTranscripts.add("[${sc.shortLabel}] ${sc.sampleSentence}")
                    }
                    withContext(Dispatchers.IO) {
                        try { Thread.sleep(350L) } catch (_: InterruptedException) {}
                    }
                }
            } finally {
                CabinNoiseSimulator.stop()
                runCatching { progressDialog.dismiss() }
                runCatching {
                    startService(Intent(this@SettingsActivity, ObdForegroundService::class.java).setAction(ObdForegroundService.ACTION_RESUME_VOICE_WATCH))
                }
            }

            if (collected.isEmpty()) {
                Toast.makeText(this@SettingsActivity, "Chưa thu được giọng nói rõ ràng, thử nói rõ hơn một chút nhé.", Toast.LENGTH_LONG).show()
                return@launch
            }

            val store = SpeakerVoiceprintStore(this@SettingsActivity)
            val validPitches = collected.map { it.pitchHz }.filter { it > 40f }
            val avgPitch = if (validPitches.isNotEmpty()) validPitches.average().toFloat() else 145f
            val primaryVecs = collected.map { it.embedding }
            val dspVecs = collected.mapNotNull { it.dspEmbedding }.filter { v ->
                primaryVecs.none { it.size == v.size }
            }

            val savedProfile = if (targetId != null && store.loadProfiles().any { it.id == targetId }) {
                for (v in primaryVecs) store.addSampleToProfile(targetId, v, avgPitch)
                for (dv in dspVecs) store.addSampleToProfile(targetId, dv, avgPitch)
                if (makeOwner) {
                    store.setOwner(targetId, targetName)
                }
                store.loadProfiles().firstOrNull { it.id == targetId }
                    ?: store.loadProfiles().firstOrNull { it.name.equals(targetName, ignoreCase = true) }
            } else {
                val created = store.enrollNamedProfile(
                    name = targetName,
                    embeddings = primaryVecs,
                    pitchHz = avgPitch,
                    makeOwner = makeOwner
                )
                for (dv in dspVecs) store.addSampleToProfile(created.id, dv, avgPitch)
                store.loadProfiles().firstOrNull { it.id == created.id } ?: created
            }

            if (savedProfile != null) {
                val bestClip = collected.mapNotNull { it.previewPcm }.maxByOrNull { it.size }
                store.updateProfileSampleMedia(
                    id = savedProfile.id,
                    transcript = collectedTranscripts.lastOrNull(),
                    pcm = bestClip
                )
                val finalProf = store.loadProfiles().firstOrNull { it.id == savedProfile.id } ?: savedProfile
                Toast.makeText(
                    this@SettingsActivity,
                    "✅ Đã lưu & gộp ${collected.size}/${scenarios.size} mẫu vào ${if (finalProf.isOwner) "👑 " else ""}${finalProf.name} (tổng ${finalProf.embeddings.size} mẫu)!",
                    Toast.LENGTH_LONG
                ).show()
            }
            showVoiceProfileManagerDialog()
        }
    }

    private fun updateLedSelectedSummary() {
        val names = mutableListOf<String>()
        if (binding.cbLedRgb.isChecked) names.add("Viền RGB 4 cạnh")
        if (binding.cbLedEq.isChecked) names.add("Cột nhạc EQ")
        if (binding.cbLedWave.isChecked) names.add("Sóng lụa")
        if (binding.cbLedAurora.isChecked) names.add("Cực quang")
        if (binding.cbLedComet.isChecked) names.add("Tia sao chổi")
        if (binding.cbLedEngine.isChecked) names.add("Vòng tua máy")
        binding.tvLedSelectedSummary.text = when {
            names.isEmpty() -> "Chưa tích chọn hiệu ứng nào (hãy chọn ít nhất 1 kiểu)"
            binding.swEdgeLedCombo.isChecked -> "Đang kết hợp (${names.size}): ${names.joinToString(" + ")}"
            binding.swEdgeLedAutoCycle.isChecked -> "Đang xoay vòng (${names.size}): ${names.joinToString(" → ")}"
            else -> "Đã chọn (${names.size}): ${names.joinToString(" + ")} — bật 'Kết hợp nhiều kiểu' hoặc 'Tự động đổi' để áp dụng"
        }
    }

    private fun persistTtsControls() {
        prefs.ttsVoicePreset = TtsVoicePreset.entries.getOrElse(binding.sectionVoice.spTtsVoiceStyle.selectedItemPosition) {
            TtsVoicePreset.SWEET_YOUNG
        }
        prefs.ttsSpeechRate = (70 + binding.sectionVoice.sbTtsRate.progress) / 100f
        prefs.ttsPitch = (75 + binding.sectionVoice.sbTtsPitch.progress) / 100f
        prefs.ttsSoftPausesEnabled = binding.sectionVoice.swTtsSoftPauses.isChecked
        prefs.ttsPreferOnlineVoice = !binding.sectionVoice.cbTtsForceOfflineVoice.isChecked
        prefs.geminiTtsEnabled = binding.sectionVoice.swGeminiFlashTts.isChecked
        val gIdx = binding.sectionVoice.spGeminiTtsVoice.selectedItemPosition
        val gVoices = com.fadil.obdhud.alert.GeminiFlashTtsEngine.CURATED_VOICES
        if (gIdx in gVoices.indices) {
            prefs.geminiTtsVoiceName = gVoices[gIdx].id
        }
        val exactIdx = binding.sectionVoice.spTtsExactVoice.selectedItemPosition
        if (exactIdx in exactVoiceIds.indices) {
            prefs.ttsExactVoiceName = exactVoiceIds[exactIdx]
        }
        prefs.replyWhileMusicPlayingEnabled = binding.sectionVoice.swReplyWhileMusicPlaying.isChecked
        prefs.ttsDuckMusicEnabled = binding.sectionVoice.swTtsDuckMusic.isChecked
        prefs.ttsDuckMusicPercent = (binding.sectionVoice.sbTtsDuckMusic.progress * 5).coerceIn(0, 100)
    }

    private fun updateTtsDuckSliderState(enabled: Boolean) {
        binding.sectionVoice.sbTtsDuckMusic.isEnabled = enabled
        binding.sectionVoice.llTtsDuckPercentContainer.alpha = if (enabled) 1.0f else 0.45f
    }

    private fun updateHomeButtonCoordsStatusUi() {
        val hasCoords = prefs.hasCustomHomeButtonCoords()
        binding.sectionVoice.tvHomeButtonCoordsStatus.text = if (hasCoords) {
            "✅ Đã lưu tọa độ nút Home (${prefs.customHomeButtonX.toInt()}, ${prefs.customHomeButtonY.toInt()}) — luôn bấm thẳng ở 0ms"
        } else {
            "Chưa chấm tọa độ — đang tự quét nút Home ảo ở 0ms (nên chấm 1 lần để trúng 100%)"
        }
        binding.sectionVoice.tvHomeButtonCoordsStatus.setTextColor(
            if (hasCoords) android.graphics.Color.parseColor("#34D399") else android.graphics.Color.parseColor("#94A3B8")
        )
        binding.sectionVoice.btnResetHomeButton.isEnabled = hasCoords
        binding.sectionVoice.btnResetHomeButton.alpha = if (hasCoords) 1f else 0.45f
    }

    private fun updateMusicAecStatusUi() {
        val active = ObdForegroundService.isMusicAecCaptureActive && prefs.twoChannelMusicAecEnabled
        suppressMusicAecSwitchCallback = true
        binding.sectionVoice.swTwoChannelMusicAec.isChecked = active
        suppressMusicAecSwitchCallback = false
        binding.sectionVoice.tvTwoChannelMusicAecStatus.text = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            "Không hỗ trợ (yêu cầu Android 10 trở lên)"
        } else {
            ObdForegroundService.getMusicAecStatusSummary()
        }
    }

    private fun formatTtsDuckLabel(percent: Int): String {
        val p = percent.coerceIn(0, 100)
        return when {
            p == 0 -> "Mức nhạc khi nói: 0% (Tạm dừng hẳn nhạc)"
            p >= 100 -> "Mức nhạc khi nói: 100% (Giữ nguyên âm lượng nhạc)"
            else -> "Mức nhạc khi nói: ${p}% (Nhỏ xuống còn ${p}%)"
        }
    }

    private fun formatTtsRateLabel(rate: Float): String {
        val desc = when {
            rate < 0.90f -> "Chậm rãi"
            rate <= 1.00f -> "Mềm mại"
            rate <= 1.12f -> "Tự nhiên"
            else -> "Nhanh gọn"
        }
        return String.format(java.util.Locale.US, "Tốc độ đọc: %.2fx (%s)", rate, desc)
    }

    private var fallbackMicTestRecognizer: SpeechRecognizer? = null

    private fun startLiveMicTestMode() {
        micTestLines.clear()
        AlwaysOnVoiceWatcher.isMicTestModeActive = true
        binding.sectionVoice.btnTestMicAsr.text = "⏹ Dừng thử"
        binding.sectionVoice.tvMicTestStatus.text = "🔴 Đang nghe..."
        binding.sectionVoice.tvMicTestTranscript.text = "🎤 Hãy nói thử một câu bình thường (nhỏ hoặc vừa) — chữ nhận diện sẽ hiện ngay tại đây..."

        var receivedLiveWatcherFrame = false
        AlwaysOnVoiceWatcher.liveTestLevelListener = { level01, rms, inSpeech ->
            receivedLiveWatcherFrame = true
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    binding.sectionVoice.pbMicTestLevel.progress = (level01 * 100f).toInt().coerceIn(0, 100)
                    binding.sectionVoice.tvMicTestStatus.text = if (inSpeech) {
                        "🟢 Đang bắt giọng (RMS ${rms.toInt()})"
                    } else {
                        "⚪ Chờ giọng (RMS ${rms.toInt()})"
                    }
                }
            }
        }
        AlwaysOnVoiceWatcher.liveTestTranscriptListener = { text, engineTag ->
            appendMicTestLine(engineTag, text)
        }

        // Nếu mic rảnh tay đang tắt hoặc AI 68M chưa sẵn sàng sau 1.2s -> tự động bật Android SpeechRecognizer dự phòng!
        binding.root.postDelayed({
            if (AlwaysOnVoiceWatcher.isMicTestModeActive && !receivedLiveWatcherFrame && !isFinishing && !isDestroyed) {
                startFallbackAndroidMicTest()
            }
        }, 1_200L)
    }

    private fun startFallbackAndroidMicTest() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            binding.sectionVoice.tvMicTestStatus.text = "⚠️ Hãy bật Mic rảnh tay"
            return
        }
        runCatching {
            fallbackMicTestRecognizer?.destroy()
            val sr = SpeechRecognizer.createSpeechRecognizer(this)
            fallbackMicTestRecognizer = sr
            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    binding.sectionVoice.tvMicTestStatus.text = "🟢 Đang nghe (Android ASR)"
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {
                    val pct = (((rmsdB + 2f) / 12f) * 100f).toInt().coerceIn(0, 100)
                    binding.sectionVoice.pbMicTestLevel.progress = pct
                }
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onError(error: Int) {
                    if (AlwaysOnVoiceWatcher.isMicTestModeActive && !isFinishing && !isDestroyed) {
                        binding.root.postDelayed({
                            if (AlwaysOnVoiceWatcher.isMicTestModeActive) startFallbackAndroidMicTest()
                        }, 500L)
                    }
                }
                override fun onResults(results: Bundle?) {
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                    if (text.isNotBlank()) appendMicTestLine("Android ASR", text)
                    if (AlwaysOnVoiceWatcher.isMicTestModeActive && !isFinishing && !isDestroyed) {
                        binding.root.postDelayed({
                            if (AlwaysOnVoiceWatcher.isMicTestModeActive) startFallbackAndroidMicTest()
                        }, 300L)
                    }
                }
                override fun onPartialResults(partialResults: Bundle?) {
                    val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                    if (partial.isNotBlank()) {
                        binding.sectionVoice.tvMicTestStatus.text = "🟡 $partial"
                    }
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "vi-VN")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            }
            sr.startListening(intent)
        }
    }

    private fun appendMicTestLine(engineTag: String, text: String) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                val timeStr = java.text.SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(java.util.Date())
                micTestLines.addFirst("[$timeStr • $engineTag] $text")
                while (micTestLines.size > 4) micTestLines.removeLast()
                binding.sectionVoice.tvMicTestTranscript.text = micTestLines.joinToString("\n")
            }
        }
    }

    private fun stopLiveMicTestMode() {
        AlwaysOnVoiceWatcher.isMicTestModeActive = false
        AlwaysOnVoiceWatcher.liveTestLevelListener = null
        AlwaysOnVoiceWatcher.liveTestTranscriptListener = null
        runCatching { fallbackMicTestRecognizer?.cancel(); fallbackMicTestRecognizer?.destroy() }
        fallbackMicTestRecognizer = null
        if (!isFinishing && !isDestroyed) {
            binding.sectionVoice.btnTestMicAsr.text = "🎤 Thử nhận diện chữ"
            binding.sectionVoice.pbMicTestLevel.progress = 0
            binding.sectionVoice.tvMicTestStatus.text = "Đã dừng"
        }
    }

    private fun updateOxproPermissionCard() {
        val accOk = OxproSystemController.isAccessibilityEnabled(this)
        val usageOk = OxproSystemController.hasUsageStatsPermission(this)
        val writeOk = OxproSystemController.hasWriteSettingsPermission(this)
        val notifOk = OxproSystemController.isNotificationListenerEnabled(this)
        val adminOk = OxproSystemController.isDeviceAdminEnabled(this)
        val lockViaAccOk = accOk && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P
        val screenOffReady = adminOk || lockViaAccOk
        val dndOk = OxproSystemController.hasNotificationPolicyAccess(this)
        val battOk = OxproSystemController.isIgnoringBatteryOptimizations(this)
        val grantedCount = listOf(accOk, usageOk, writeOk, notifOk, screenOffReady, dndOk, battOk).count { it }
        val fg = OxproSystemController.getCurrentForegroundApp(this)?.second ?: "Chưa đọc được"

        stylePermButton(binding.btnEnableOxproAccessibility, accOk, "✓ Trợ năng OXPRO", "Bật Trợ năng OXPRO", "#0EA5E9")
        stylePermButton(binding.btnEnableOxproUsageStats, usageOk, "✓ App đang mở", "Đọc App đang mở", "#334155")
        stylePermButton(binding.btnEnableOxproWriteSettings, writeOk, "✓ Chỉnh độ sáng", "Chỉnh độ sáng", "#334155")
        stylePermButton(binding.btnEnableOxproNotifListener, notifOk, "✓ Thông báo & Nhạc", "Đọc Thông báo & Nhạc", "#1E3A8A")
        stylePermButton(
            binding.btnEnableOxproDeviceAdmin,
            screenOffReady,
            if (adminOk) "✓ Quản trị Tắt màn" else "✓ Tắt màn (Trợ năng)",
            "Quản trị Tắt màn",
            "#334155"
        )
        stylePermButton(binding.btnEnableOxproDndPolicy, dndOk, "✓ Âm lượng / DND", "Âm lượng / DND", "#334155")

        binding.tvOxproPermStatus.text = buildString {
            append("📊 Đã cấp $grantedCount/7 quyền hệ thống OXPRO\n")
            append(if (accOk) "✅ Trợ năng: ĐÃ CẤP" else "⚠️ Trợ năng: Chưa cấp")
            append("  •  ")
            append(if (notifOk) "✅ Thông báo & Nhạc: ĐÃ CẤP" else "○ Thông báo & Nhạc: Chưa cấp")
            append("\n")
            append(if (usageOk) "✅ App đang mở: ĐÃ CẤP" else "○ App đang mở: Chưa cấp")
            append("  •  ")
            append(if (writeOk) "✅ Độ sáng: ĐÃ CẤP" else "○ Độ sáng: Chưa cấp")
            append("  •  ")
            append(
                when {
                    adminOk -> "✅ Tắt màn: ĐÃ CẤP"
                    lockViaAccOk -> "✅ Tắt màn: Sẵn sàng (Trợ năng)"
                    else -> "○ Tắt màn: Chưa cấp"
                }
            )
            append("\n")
            append(if (dndOk) "✅ DND: ĐÃ CẤP" else "○ DND: Chưa cấp")
            append("  •  ")
            append(if (battOk) "✅ Chống tắt nền: ĐÃ CẤP" else "○ Tối ưu pin: Chưa cấp")
            if (accOk || usageOk) append("\n📱 App gần nhất nhận được: $fg")
        }
    }

    private fun formatMicSensitivityLabel(pct: Int): String {
        val desc = when {
            pct <= 70 -> "Giảm nhạy — chống ồn cabin mạnh"
            pct <= 100 -> "Tiêu chuẩn"
            pct <= 150 -> "Nhạy vừa — nói nhỏ vẫn bắt"
            pct <= 220 -> "Nhạy cao — nói khẽ vẫn nghe rõ"
            else -> "Siêu nhạy — thu cực xa toàn xe"
        }
        return "🎙️ Độ nhạy Mic: ${pct}% ($desc)"
    }

    private fun formatTtsPitchLabel(pitch: Float): String {
        val desc = when {
            pitch < 0.96f -> "Trầm ấm"
            pitch < 1.06f -> "Trung tính"
            pitch <= 1.16f -> "Nữ dịu dàng"
            else -> "Nữ thanh ngọt"
        }
        return String.format(java.util.Locale.US, "Độ cao giọng: %.2f (%s)", pitch, desc)
    }

    private fun refreshGroqStatusSummary() {
        val keys = GroqApiEngine.parseKeysFromRaw(binding.sectionVoice.etGroqApiKeys.text?.toString().orEmpty())
        if (keys.isEmpty()) {
            binding.sectionVoice.tvGroqKeyStatus.setTextColor(android.graphics.Color.parseColor("#94A3B8"))
            binding.sectionVoice.tvGroqKeyStatus.text = "Chưa có Groq API Key (dán khóa gsk_... hoặc bấm '+ Thêm key')."
        } else {
            val estDaily = keys.size * 300
            binding.sectionVoice.tvGroqKeyStatus.setTextColor(android.graphics.Color.parseColor("#4ADE80"))
            binding.sectionVoice.tvGroqKeyStatus.text = "✅ Đã nạp ${keys.size} Groq API Key (xoay vòng 3 model ≈ $estDaily lượt/ngày miễn phí)."
        }
    }

    private fun showAddGroqKeyDialog() {
        val input = android.widget.EditText(this).apply {
            hint = "Dán 1 hoặc nhiều khóa gsk_... (mỗi dòng 1 khóa)"
            minLines = 2
            maxLines = 6
            setTextColor(android.graphics.Color.WHITE)
            setHintTextColor(android.graphics.Color.parseColor("#94A3B8"))
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Thêm Groq API Key")
            .setView(input)
            .setPositiveButton("Thêm") { _, _ ->
                val newKeys = GroqApiEngine.parseKeysFromRaw(input.text?.toString().orEmpty())
                if (newKeys.isEmpty()) {
                    Toast.makeText(this, "Không tìm thấy khóa gsk_... hợp lệ.", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val merged = linkedSetOf<String>()
                merged.addAll(GroqApiEngine.parseKeysFromRaw(binding.sectionVoice.etGroqApiKeys.text?.toString().orEmpty()))
                merged.addAll(newKeys)
                val list = merged.toList()
                prefs.setGroqApiKeyList(list)
                binding.sectionVoice.etGroqApiKeys.setText(prefs.groqApiKeysRaw)
                refreshGroqStatusSummary()
                Toast.makeText(this, "Đã lưu tổng cộng ${list.size} Groq API Key.", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun showManageGroqKeysDialog() {
        val keys = GroqApiEngine.parseKeysFromRaw(binding.sectionVoice.etGroqApiKeys.text?.toString().orEmpty()).toMutableList()
        if (keys.isEmpty()) {
            Toast.makeText(this, "Chưa có Groq API Key nào để sửa hoặc xóa.", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = keys.mapIndexed { idx, k -> "${idx + 1}. ${GroqApiEngine.maskKey(k)}" }.toTypedArray()
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Chọn Groq Key để sửa hoặc xóa (${keys.size})")
            .setItems(labels) { _, which ->
                val target = keys[which]
                val editInput = android.widget.EditText(this).apply {
                    setText(target)
                    setSingleLine(true)
                    setTextColor(android.graphics.Color.WHITE)
                }
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle("Sửa hoặc xóa Key #${which + 1}")
                    .setView(editInput)
                    .setPositiveButton("Lưu sửa") { _, _ ->
                        val updated = editInput.text?.toString().orEmpty().trim()
                        if (!updated.startsWith("gsk_") || updated.length < 20) {
                            Toast.makeText(this, "Khóa phải bắt đầu bằng gsk_... hợp lệ.", Toast.LENGTH_SHORT).show()
                            return@setPositiveButton
                        }
                        keys[which] = updated
                        prefs.setGroqApiKeyList(keys)
                        binding.sectionVoice.etGroqApiKeys.setText(prefs.groqApiKeysRaw)
                        refreshGroqStatusSummary()
                    }
                    .setNeutralButton("Xóa key này") { _, _ ->
                        keys.removeAt(which)
                        prefs.setGroqApiKeyList(keys)
                        binding.sectionVoice.etGroqApiKeys.setText(prefs.groqApiKeysRaw)
                        refreshGroqStatusSummary()
                        Toast.makeText(this, "Đã xóa Key #${which + 1}.", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("Đóng", null)
                    .show()
            }
            .setNeutralButton("Xóa tất cả") { _, _ ->
                prefs.setGroqApiKeyList(emptyList())
                binding.sectionVoice.etGroqApiKeys.setText("")
                refreshGroqStatusSummary()
                Toast.makeText(this, "Đã xóa toàn bộ Groq API Key.", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private fun capturePreviewSnapshot(): LivePreviewSnapshot = LivePreviewSnapshot(
        hudStyle = prefs.hudStyle,
        simpleBeginnerModeEnabled = prefs.simpleBeginnerModeEnabled,
        smartAutoHudEnabled = prefs.smartAutoHudEnabled,
        nightDimmingEnabled = prefs.nightDimmingEnabled,
        overlayOnTopOfVietmapEnabled = prefs.overlayOnTopOfVietmapEnabled,
        overlayAlphaPercent = prefs.overlayAlphaPercent,
        widgetScalePercent = prefs.widgetScalePercent,
        overlayFontSp = prefs.overlayFontSp,
        showEct = prefs.showEct,
        showVoltage = prefs.showVoltage,
        showRpm = prefs.showRpm,
        showSpeed = prefs.showSpeed,
        showLoad = prefs.showLoad,
        showThrottle = prefs.showThrottle,
        showFuelTrim = prefs.showFuelTrim,
        showFuelEco = prefs.showFuelEco,
        showAltitudeSlope = prefs.showAltitudeSlope,
        showCvtOil = prefs.showCvtOil,
        showFuelLevel = prefs.showFuelLevel,
        showCoolingFan = prefs.showCoolingFan,
        miniOverlayAlphaPercent = prefs.miniOverlayAlphaPercent,
        miniWidgetScalePercent = prefs.miniWidgetScalePercent,
        miniOverlayFontSp = prefs.miniOverlayFontSp,
        miniShowSpeed = prefs.miniShowSpeed,
        miniShowEct = prefs.miniShowEct,
        miniShowVoltage = prefs.miniShowVoltage,
        miniShowCvtOil = prefs.miniShowCvtOil,
        miniShowFuelLevel = prefs.miniShowFuelLevel,
        miniShowRpm = prefs.miniShowRpm,
        miniShowCoolingFan = prefs.miniShowCoolingFan,
        miniShowLoad = prefs.miniShowLoad,
        miniShowAltitudeSlope = prefs.miniShowAltitudeSlope,
        edgeLedEnabled = prefs.edgeLedEnabled,
        edgeLedMode = prefs.edgeLedMode,
        edgeLedThicknessDp = prefs.edgeLedThicknessDp,
        edgeLedBrightnessPct = prefs.edgeLedBrightnessPct,
        edgeLedBrightRgbPct = prefs.edgeLedBrightRgbPct,
        edgeLedBrightEqPct = prefs.edgeLedBrightEqPct,
        edgeLedBrightWavePct = prefs.edgeLedBrightWavePct,
        edgeLedBrightAuroraPct = prefs.edgeLedBrightAuroraPct,
        edgeLedBrightCometPct = prefs.edgeLedBrightCometPct,
        edgeLedBrightEnginePct = prefs.edgeLedBrightEnginePct,
        edgeLedAutoCycle = prefs.edgeLedAutoCycle,
        edgeLedComboEnabled = prefs.edgeLedComboEnabled,
        edgeLedAutoCycleSec = prefs.edgeLedAutoCycleSec,
        edgeLedSelectedModes = prefs.edgeLedSelectedModes.toList(),
        ttsVoicePreset = prefs.ttsVoicePreset,
        ttsSpeechRate = prefs.ttsSpeechRate,
        ttsPitch = prefs.ttsPitch,
        ttsSoftPausesEnabled = prefs.ttsSoftPausesEnabled,
        ttsPreferOnlineVoice = prefs.ttsPreferOnlineVoice,
        ttsExactVoiceName = prefs.ttsExactVoiceName,
        geminiTtsEnabled = prefs.geminiTtsEnabled,
        geminiTtsVoiceName = prefs.geminiTtsVoiceName,
        replyWhileMusicPlayingEnabled = prefs.replyWhileMusicPlayingEnabled,
        ttsDuckMusicEnabled = prefs.ttsDuckMusicEnabled,
        ttsDuckMusicPercent = prefs.ttsDuckMusicPercent
    )

    private fun scheduleLivePreview(immediate: Boolean = false) {
        if (isBindingInitialValues) return
        previewDirty = true
        previewHandler.removeCallbacks(livePreviewRunnable)
        if (immediate) {
            applyLivePreviewNow()
        } else {
            previewHandler.postDelayed(livePreviewRunnable, 65L)
        }
    }

    private fun applyLivePreviewNow() {
        if (isFinishing || isDestroyed) return
        prefs.hudStyle = HudStyle.entries.getOrElse(binding.spHudStyle.selectedItemPosition) { prefs.hudStyle }
        prefs.simpleBeginnerModeEnabled = binding.swSimpleBeginnerMode.isChecked
        prefs.smartAutoHudEnabled = binding.swSmartAutoHud.isChecked
        prefs.nightDimmingEnabled = binding.swNightDim.isChecked
        prefs.overlayOnTopOfVietmapEnabled = binding.swOverlayOnTopVietmap.isChecked
        prefs.overlayAlphaPercent = binding.sbAlpha.progress + 30
        prefs.widgetScalePercent = (binding.sbWidgetScale.progress + 60).coerceIn(60, 480)
        prefs.overlayFontSp = (binding.sbFontSize.progress + 11).coerceIn(11, 72)
        prefs.showEct = binding.cbEct.isChecked
        prefs.showVoltage = binding.cbVolt.isChecked
        prefs.showRpm = binding.cbRpm.isChecked
        prefs.showSpeed = binding.cbSpeed.isChecked
        prefs.showLoad = binding.cbLoad.isChecked
        prefs.showThrottle = binding.cbThrottle.isChecked
        prefs.showFuelTrim = binding.cbFuelTrim.isChecked
        prefs.showFuelEco = binding.cbFuelEco.isChecked
        prefs.showAltitudeSlope = binding.cbAltitudeSlope.isChecked
        prefs.showCvtOil = binding.cbCvtOil.isChecked
        prefs.showFuelLevel = binding.cbFuelLevel.isChecked
        prefs.showCoolingFan = binding.cbCoolingFan.isChecked
        prefs.miniOverlayAlphaPercent = binding.sbMiniAlpha.progress + 30
        prefs.miniWidgetScalePercent = (binding.sbMiniScale.progress + 60).coerceIn(60, 480)
        prefs.miniOverlayFontSp = (binding.sbMiniFontSize.progress + 9).coerceIn(9, 72)
        prefs.miniShowSpeed = binding.cbMiniSpeed.isChecked
        prefs.miniShowEct = binding.cbMiniEct.isChecked
        prefs.miniShowVoltage = binding.cbMiniVolt.isChecked
        prefs.miniShowCvtOil = binding.cbMiniCvtOil.isChecked
        prefs.miniShowFuelLevel = binding.cbMiniFuelLevel.isChecked
        prefs.miniShowRpm = binding.cbMiniRpm.isChecked
        prefs.miniShowCoolingFan = binding.cbMiniCoolingFan.isChecked
        prefs.miniShowLoad = binding.cbMiniLoad.isChecked
        prefs.miniShowAltitudeSlope = binding.cbMiniAltitudeSlope.isChecked
        prefs.edgeLedEnabled = binding.swEdgeLedEnabled.isChecked
        prefs.edgeLedMode = EdgeLedMode.entries.getOrElse(binding.spEdgeLedMode.selectedItemPosition) { prefs.edgeLedMode }
        prefs.edgeLedThicknessDp = binding.sbLedThickness.progress + 3
        prefs.edgeLedBrightnessPct = 25 + binding.sbLedBrightness.progress * 5
        prefs.edgeLedBrightRgbPct = 25 + binding.sbLedBrightRgb.progress * 5
        prefs.edgeLedBrightEqPct = 25 + binding.sbLedBrightEq.progress * 5
        prefs.edgeLedBrightWavePct = 25 + binding.sbLedBrightWave.progress * 5
        prefs.edgeLedBrightAuroraPct = 25 + binding.sbLedBrightAurora.progress * 5
        prefs.edgeLedBrightCometPct = 25 + binding.sbLedBrightComet.progress * 5
        prefs.edgeLedBrightEnginePct = 25 + binding.sbLedBrightEngine.progress * 5
        prefs.edgeLedAutoCycle = binding.swEdgeLedAutoCycle.isChecked
        prefs.edgeLedComboEnabled = binding.swEdgeLedCombo.isChecked
        prefs.edgeLedAutoCycleSec = 10 + binding.sbLedCycleSec.progress * 5
        val pickedModes = mutableListOf<EdgeLedMode>()
        if (binding.cbLedRgb.isChecked) pickedModes.add(EdgeLedMode.MUSIC_REACTIVE)
        if (binding.cbLedEq.isChecked) pickedModes.add(EdgeLedMode.MUSIC_EQ_OVERLAY)
        if (binding.cbLedWave.isChecked) pickedModes.add(EdgeLedMode.MUSIC_WAVE_OVERLAY)
        if (binding.cbLedAurora.isChecked) pickedModes.add(EdgeLedMode.VIP_AURORA_PULSE)
        if (binding.cbLedComet.isChecked) pickedModes.add(EdgeLedMode.VIP_STROBE_BEAM)
        if (binding.cbLedEngine.isChecked) pickedModes.add(EdgeLedMode.ENGINE_AMBIENT)
        if (pickedModes.isNotEmpty()) prefs.edgeLedSelectedModes = pickedModes
        dispatchVisualPreviewRefresh()
    }

    private fun dispatchVisualPreviewRefresh() {
        runCatching {
            startService(
                Intent(this, ObdForegroundService::class.java)
                    .setAction(ObdForegroundService.ACTION_PREVIEW_VISUALS)
            )
        }
    }

    private fun revertPreviewIfUnsaved(showToast: Boolean = false) {
        previewHandler.removeCallbacks(livePreviewRunnable)
        if (hasSavedSettings || !previewDirty) return
        val snap = initialPreviewSnapshot ?: return
        prefs.hudStyle = snap.hudStyle
        prefs.simpleBeginnerModeEnabled = snap.simpleBeginnerModeEnabled
        prefs.smartAutoHudEnabled = snap.smartAutoHudEnabled
        prefs.nightDimmingEnabled = snap.nightDimmingEnabled
        prefs.overlayOnTopOfVietmapEnabled = snap.overlayOnTopOfVietmapEnabled
        prefs.overlayAlphaPercent = snap.overlayAlphaPercent
        prefs.widgetScalePercent = snap.widgetScalePercent
        prefs.overlayFontSp = snap.overlayFontSp
        prefs.showEct = snap.showEct
        prefs.showVoltage = snap.showVoltage
        prefs.showRpm = snap.showRpm
        prefs.showSpeed = snap.showSpeed
        prefs.showLoad = snap.showLoad
        prefs.showThrottle = snap.showThrottle
        prefs.showFuelTrim = snap.showFuelTrim
        prefs.showFuelEco = snap.showFuelEco
        prefs.showAltitudeSlope = snap.showAltitudeSlope
        prefs.showCvtOil = snap.showCvtOil
        prefs.showFuelLevel = snap.showFuelLevel
        prefs.showCoolingFan = snap.showCoolingFan
        prefs.miniOverlayAlphaPercent = snap.miniOverlayAlphaPercent
        prefs.miniWidgetScalePercent = snap.miniWidgetScalePercent
        prefs.miniOverlayFontSp = snap.miniOverlayFontSp
        prefs.miniShowSpeed = snap.miniShowSpeed
        prefs.miniShowEct = snap.miniShowEct
        prefs.miniShowVoltage = snap.miniShowVoltage
        prefs.miniShowCvtOil = snap.miniShowCvtOil
        prefs.miniShowFuelLevel = snap.miniShowFuelLevel
        prefs.miniShowRpm = snap.miniShowRpm
        prefs.miniShowCoolingFan = snap.miniShowCoolingFan
        prefs.miniShowLoad = snap.miniShowLoad
        prefs.miniShowAltitudeSlope = snap.miniShowAltitudeSlope
        prefs.edgeLedEnabled = snap.edgeLedEnabled
        prefs.edgeLedMode = snap.edgeLedMode
        prefs.edgeLedThicknessDp = snap.edgeLedThicknessDp
        prefs.edgeLedBrightnessPct = snap.edgeLedBrightnessPct
        prefs.edgeLedBrightRgbPct = snap.edgeLedBrightRgbPct
        prefs.edgeLedBrightEqPct = snap.edgeLedBrightEqPct
        prefs.edgeLedBrightWavePct = snap.edgeLedBrightWavePct
        prefs.edgeLedBrightAuroraPct = snap.edgeLedBrightAuroraPct
        prefs.edgeLedBrightCometPct = snap.edgeLedBrightCometPct
        prefs.edgeLedBrightEnginePct = snap.edgeLedBrightEnginePct
        prefs.edgeLedAutoCycle = snap.edgeLedAutoCycle
        prefs.edgeLedComboEnabled = snap.edgeLedComboEnabled
        prefs.edgeLedAutoCycleSec = snap.edgeLedAutoCycleSec
        if (snap.edgeLedSelectedModes.isNotEmpty()) {
            prefs.edgeLedSelectedModes = snap.edgeLedSelectedModes
        }
        prefs.ttsVoicePreset = snap.ttsVoicePreset
        prefs.ttsSpeechRate = snap.ttsSpeechRate
        prefs.ttsPitch = snap.ttsPitch
        prefs.ttsSoftPausesEnabled = snap.ttsSoftPausesEnabled
        prefs.ttsPreferOnlineVoice = snap.ttsPreferOnlineVoice
        prefs.ttsExactVoiceName = snap.ttsExactVoiceName
        prefs.geminiTtsEnabled = snap.geminiTtsEnabled
        prefs.geminiTtsVoiceName = snap.geminiTtsVoiceName
        prefs.replyWhileMusicPlayingEnabled = snap.replyWhileMusicPlayingEnabled
        prefs.ttsDuckMusicEnabled = snap.ttsDuckMusicEnabled
        prefs.ttsDuckMusicPercent = snap.ttsDuckMusicPercent
        previewDirty = false
        dispatchVisualPreviewRefresh()
        if (showToast) {
            Toast.makeText(this, "Chưa lưu — đã hoàn tác hiệu ứng về cài đặt cũ", Toast.LENGTH_SHORT).show()
        }
    }

    override fun finish() {
        revertPreviewIfUnsaved(showToast = true)
        super.finish()
    }

    private fun formatGoogleViVoiceLabel(voice: android.speech.tts.Voice): String {
        val raw = voice.name
        val low = raw.lowercase(java.util.Locale.ROOT)
        val isOnline = voice.isNetworkConnectionRequired || low.contains("-network")
        val modeTag = if (isOnline) "🌐 Online" else "📱 Offline"
        val roleTag = when {
            low.contains("-gft") -> "Nữ chuẩn 1 (GFT)"
            low.contains("-vic") -> "Nữ nhẹ nhàng (VIC)"
            low.contains("-vie") -> "Nữ trầm ấm (VIE)"
            low.contains("-vid") -> "Nam trầm (VID)"
            low.contains("-vif") -> "Nam trẻ (VIF)"
            low.contains("female") || low.contains("-nu") -> "Nữ"
            low.contains("male") -> "Nam"
            else -> "Tiếng Việt"
        }
        return "$modeTag • $roleTag [$raw]"
    }

    private fun setupExactGoogleVoicePicker() {
        val sp = binding.sectionVoice.spTtsExactVoice
        val btn = binding.sectionVoice.btnPreviewExactVoice
        val tvHint = binding.sectionVoice.tvExactVoiceHint

        fun bindVoiceItems(voices: List<android.speech.tts.Voice>) {
            val labels = mutableListOf("🎯 Tự động theo Phong cách (mặc định)")
            exactVoiceIds.clear()
            exactVoiceIds.add("")

            val sorted = voices.sortedWith(
                compareByDescending<android.speech.tts.Voice> {
                    it.isNetworkConnectionRequired || it.name.lowercase(java.util.Locale.ROOT).contains("-network")
                }.thenBy { it.name.lowercase(java.util.Locale.ROOT) }
            )
            for (v in sorted) {
                exactVoiceIds.add(v.name)
                labels.add(formatGoogleViVoiceLabel(v))
            }

            val savedExact = prefs.ttsExactVoiceName
            if (savedExact.isNotBlank() && exactVoiceIds.none { it.equals(savedExact, ignoreCase = true) }) {
                exactVoiceIds.add(savedExact)
                labels.add("🔒 Đang khóa [$savedExact]")
            }

            val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels)
            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            exactVoiceSpinnerInitialized = false
            sp.adapter = adapter

            val targetIdx = if (savedExact.isBlank()) {
                0
            } else {
                exactVoiceIds.indexOfFirst { it.equals(savedExact, ignoreCase = true) }.coerceAtLeast(0)
            }
            sp.setSelection(targetIdx, false)

            val onlineCount = sorted.count { it.isNetworkConnectionRequired || it.name.lowercase(java.util.Locale.ROOT).contains("-network") }
            val offlineCount = sorted.size - onlineCount
            tvHint.text = if (sorted.isEmpty()) {
                "Không dò thấy giọng Google tiếng Việt trên máy. Hãy kiểm tra cài đặt Google Speech Services."
            } else {
                "Đã dò thấy ${sorted.size} giọng Google tiếng Việt ($onlineCount Online, $offlineCount Offline). Chọn từng giọng rồi bấm 🔊 Nghe thử để khóa đúng giọng bạn thích."
            }
        }

        // Khởi tạo trước khi TTS sẵn sàng
        bindVoiceItems(emptyList())
        sp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!exactVoiceSpinnerInitialized) {
                    exactVoiceSpinnerInitialized = true
                    return
                }
                if (position in exactVoiceIds.indices) {
                    val chosen = exactVoiceIds[position]
                    prefs.ttsExactVoiceName = chosen
                    if (chosen.isNotBlank()) {
                        val isOnline = chosen.lowercase(java.util.Locale.ROOT).contains("-network")
                        binding.sectionVoice.cbTtsForceOfflineVoice.isChecked = !isOnline
                        prefs.ttsPreferOnlineVoice = isOnline
                    }
                    scheduleLivePreview(immediate = true)
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        btn.setOnClickListener {
            val engine = previewTtsEngine
            if (engine == null || !previewTtsReady) {
                Toast.makeText(this, "Đang khởi tạo Google TTS, thử lại sau 1 giây...", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val pos = sp.selectedItemPosition
            val chosenId = exactVoiceIds.getOrNull(pos).orEmpty()
            val allVoices = runCatching { engine.voices }.getOrNull().orEmpty()
            val viVoices = allVoices.filter { v ->
                val lang = v.locale?.language?.lowercase(java.util.Locale.ROOT) ?: ""
                lang == "vi" || v.name.lowercase(java.util.Locale.ROOT).startsWith("vi-")
            }
            val targetVoice = if (chosenId.isNotBlank()) {
                viVoices.firstOrNull { it.name.equals(chosenId, ignoreCase = true) }
            } else {
                val wantOnline = !binding.sectionVoice.cbTtsForceOfflineVoice.isChecked
                viVoices.firstOrNull { v ->
                    val isOn = v.isNetworkConnectionRequired || v.name.lowercase(java.util.Locale.ROOT).contains("-network")
                    isOn == wantOnline
                } ?: viVoices.firstOrNull()
            }
            val rate = (70 + binding.sectionVoice.sbTtsRate.progress) / 100f
            val pitch = (75 + binding.sectionVoice.sbTtsPitch.progress) / 100f
            runCatching {
                engine.stop()
                if (targetVoice != null) {
                    engine.voice = targetVoice
                } else {
                    engine.setLanguage(java.util.Locale("vi", "VN"))
                }
                engine.setSpeechRate(rate)
                engine.setPitch(pitch)
                val driverName = binding.sectionVoice.etDriverName.text?.toString()?.trim().takeUnless { it.isNullOrBlank() } ?: "anh"
                val sample = "Chào $driverName, đây là giọng đọc trợ lý Fadil đang phát thử. Chúc $driverName lái xe an toàn trên mọi nẻo đường."
                engine.speak(sample, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "preview_exact_voice_${System.currentTimeMillis()}")
            }
        }

        if (previewTtsEngine == null) {
            previewTtsEngine = android.speech.tts.TextToSpeech(applicationContext) { status ->
                previewTtsReady = (status == android.speech.tts.TextToSpeech.SUCCESS)
                if (previewTtsReady) {
                    val eng = previewTtsEngine ?: return@TextToSpeech
                    runCatching { eng.setLanguage(java.util.Locale("vi", "VN")) }
                    val viVoices = runCatching { eng.voices }.getOrNull().orEmpty().filter { v ->
                        val lang = v.locale?.language?.lowercase(java.util.Locale.ROOT) ?: ""
                        lang == "vi" || v.name.lowercase(java.util.Locale.ROOT).startsWith("vi-")
                    }
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            bindVoiceItems(viVoices)
                        }
                    }
                }
            }
        } else if (previewTtsReady) {
            val viVoices = runCatching { previewTtsEngine?.voices }.getOrNull().orEmpty().filter { v ->
                val lang = v.locale?.language?.lowercase(java.util.Locale.ROOT) ?: ""
                lang == "vi" || v.name.lowercase(java.util.Locale.ROOT).startsWith("vi-")
            }
            bindVoiceItems(viVoices)
        }
    }

    private fun setupGeminiFlashTtsControls() {
        val sw = binding.sectionVoice.swGeminiFlashTts
        val sp = binding.sectionVoice.spGeminiTtsVoice
        val btn = binding.sectionVoice.btnPreviewGeminiTts
        val tvHint = binding.sectionVoice.tvGeminiTtsHint
        val voices = com.fadil.obdhud.alert.GeminiFlashTtsEngine.CURATED_VOICES

        sw.isChecked = prefs.geminiTtsEnabled
        sw.setOnCheckedChangeListener { _, checked ->
            prefs.geminiTtsEnabled = checked
            if (checked && binding.sectionVoice.cbTtsForceOfflineVoice.isChecked) {
                binding.sectionVoice.cbTtsForceOfflineVoice.isChecked = false
                prefs.ttsPreferOnlineVoice = true
            }
            scheduleLivePreview(immediate = true)
        }

        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, voices.map { it.label })
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        geminiVoiceSpinnerInitialized = false
        sp.adapter = adapter
        val curIdx = voices.indexOfFirst { it.id.equals(prefs.geminiTtsVoiceName, ignoreCase = true) }.coerceAtLeast(0)
        sp.setSelection(curIdx, false)
        sp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!geminiVoiceSpinnerInitialized) {
                    geminiVoiceSpinnerInitialized = true
                    return
                }
                if (position in voices.indices) {
                    prefs.geminiTtsVoiceName = voices[position].id
                    scheduleLivePreview(immediate = true)
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        btn.setOnClickListener {
            val idx = sp.selectedItemPosition.coerceIn(0, voices.lastIndex)
            val chosen = voices[idx]
            btn.isEnabled = false
            tvHint.text = "⏳ Đang gọi Gemini 3.8 Flash TTS giọng ${chosen.id}..."
            val driverName = binding.sectionVoice.etDriverName.text?.toString()?.trim().takeUnless { it.isNullOrBlank() } ?: "anh"
            val sample = "Chào $driverName, đây là giọng AI Gemini 3.8 Flash TTS ${chosen.id}. Chúc $driverName lái xe an toàn và thật nhiều niềm vui trên mọi nẻo đường."
            keyTestExecutor.execute {
                val tmpWav = java.io.File(cacheDir, "preview_gemini_tts.wav")
                val res = com.fadil.obdhud.alert.GeminiFlashTtsEngine.synthesizeToWav(
                    applicationContext, prefs, sample, tmpWav, chosen.id
                )
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    btn.isEnabled = true
                    if (res.ok) {
                        tvHint.text = "✅ Đang phát giọng ${chosen.id} (${res.modelUsed}, 24 kHz)."
                    } else {
                        tvHint.text = "⚠️ Không tạo được giọng ${chosen.id}: ${res.errorMessage}"
                        Toast.makeText(this, "Gemini TTS: ${res.errorMessage}", Toast.LENGTH_LONG).show()
                    }
                }
                if (res.ok && tmpWav.exists() && tmpWav.length() > 44L) {
                    playPreviewWavFile(tmpWav)
                }
            }
        }
    }

    private fun playPreviewWavFile(wavFile: java.io.File) {
        runCatching {
            geminiPreviewTrack?.let { old ->
                runCatching { old.stop() }
                runCatching { old.release() }
            }
            geminiPreviewTrack = null

            val wav = wavFile.readBytes()
            if (wav.size < 44) return
            val bb = java.nio.ByteBuffer.wrap(wav).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            var sampleRate = 24000
            var channels = 1
            var dataOffset = 44
            var dataSize = (wav.size - 44).coerceAtLeast(0)
            var pos = 12
            while (pos + 8 <= wav.size) {
                val id = String(wav, pos, 4, Charsets.US_ASCII)
                val sz = bb.getInt(pos + 4).coerceAtLeast(0)
                val bodyStart = pos + 8
                if (id == "fmt " && bodyStart + 16 <= wav.size) {
                    channels = bb.getShort(bodyStart + 2).toInt().coerceIn(1, 2)
                    sampleRate = bb.getInt(bodyStart + 4).coerceIn(8000, 48000)
                } else if (id == "data") {
                    dataOffset = bodyStart
                    dataSize = sz.coerceAtMost((wav.size - bodyStart).coerceAtLeast(0))
                    break
                }
                pos = bodyStart + sz + (sz and 1)
            }
            if (dataSize < 2) return
            val chMask = if (channels == 2) android.media.AudioFormat.CHANNEL_OUT_STEREO else android.media.AudioFormat.CHANNEL_OUT_MONO
            val minBuf = android.media.AudioTrack.getMinBufferSize(sampleRate, chMask, android.media.AudioFormat.ENCODING_PCM_16BIT)
            val attrs = android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val fmt = android.media.AudioFormat.Builder()
                .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(chMask)
                .build()
            val track = android.media.AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(maxOf(minBuf * 2, 8192))
                .setTransferMode(android.media.AudioTrack.MODE_STREAM)
                .build()
            geminiPreviewTrack = track
            track.play()
            var written = 0
            while (written < dataSize) {
                val len = minOf(4096, dataSize - written)
                val n = track.write(wav, dataOffset + written, len)
                if (n <= 0) break
                written += n
            }
            runCatching { track.stop() }
            runCatching { track.release() }
            if (geminiPreviewTrack === track) geminiPreviewTrack = null
        }
    }

    override fun onDestroy() {
        revertPreviewIfUnsaved(showToast = false)
        runCatching {
            geminiPreviewTrack?.stop()
            geminiPreviewTrack?.release()
            geminiPreviewTrack = null
        }
        runCatching {
            previewTtsEngine?.stop()
            previewTtsEngine?.shutdown()
            previewTtsEngine = null
        }
        runCatching { keyTestExecutor.shutdownNow() }
        super.onDestroy()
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
                    val svc = ObdForegroundService.activeInstance
                    if (svc == null) {
                        tvTestResult.text = "Dịch vụ OBD2 chưa chạy."
                        return@launch
                    }
                    val (raw, parsed) = svc.testCustomPid(cfg)
                    tvTestResult.text = "Phản hồi thô: $raw\nGiá trị tính được: ${parsed ?: "Không giải mã được"}"
                }
            }
            val btnScan = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
            btnScan.setOnClickListener {
                btnScan.isEnabled = false
                btnScan.text = "ĐANG QUÉT..."
                tvTestResult.text = "⏳ Đang tạm dừng HUD nền & bắt đầu quét nhanh 12 hộp ECU..."
                lifecycleScope.launch {
                    val svc = ObdForegroundService.activeInstance
                    if (svc == null) {
                        tvTestResult.text = "Dịch vụ OBD2 chưa chạy."
                        btnScan.isEnabled = true
                        btnScan.text = "QUÉT PID ẨN TỰ ĐỘNG"
                        return@launch
                    }
                    svc.setScanPaused(true)
                    try {
                        val updateProgress: (String) -> Unit = { msg ->
                            runOnUiThread { tvTestResult.text = msg }
                        }
                        val ecuProbes = runCatching { svc.probeActiveEcuModules(updateProgress) }.getOrDefault(emptyList())
                        val aliveSet = ecuProbes.filter { it.second }.map { it.first.header.uppercase(java.util.Locale.ROOT) }.toSet()
                        val aliveEcus = ecuProbes.filter { it.second }.map { "${it.first.header} (${it.first.label})" }
                        val ecuLine = if (aliveEcus.isNotEmpty()) {
                            "🔌 Hộp ECU mở cổng HS-CAN (${aliveEcus.size}/12):\n${aliveEcus.joinToString(", ")}\n\n"
                        } else {
                            "🔌 Chưa nhận diện được hộp ECU phụ (chỉ có 7E0/7DF chuẩn).\n\n"
                        }

                        val mode01Supported = runCatching { svc.scanSupportedMode01Pids(updateProgress) }.getOrDefault(emptyList())
                        val mode01Section = if (mode01Supported.isNotEmpty()) {
                            "📋 Toàn bộ SAE Mode 01 xe hỗ trợ (${mode01Supported.size} mã):\n" +
                                mode01Supported.joinToString(", ") { (pid, name) ->
                                    String.format(java.util.Locale.US, "01%02X (%s)", pid, name)
                                } + "\n\n"
                        } else ""

                        val results = svc.scanHiddenPids(aliveEcuHeaders = aliveSet, onProgress = updateProgress)
                    val found = results.filter { it.supported }
                    val reportText = if (found.isEmpty()) {
                        "${ecuLine}${mode01Section}Không có PID mở rộng nào phản hồi trên adapter/chế độ hiện tại."
                    } else {
                        val first = found.first().candidate.config
                        swEnable.isChecked = true
                        etName.setText(first.name)
                        etHeader.setText(first.header)
                        etCmd.setText(first.command)
                        etFormula.setText(first.formula)
                        etUnit.setText(first.unit)
                        "${ecuLine}🎯 Quét sâu GM/Fadil: tìm thấy ${found.size}/${results.size} PID mở rộng:\n" +
                            found.joinToString("\n") { r ->
                                val v = r.parsedValue?.let { String.format(java.util.Locale.US, "%.1f", it) } ?: "--"
                                val u = if (r.candidate.config.unit.isNotBlank()) " ${r.candidate.config.unit}" else ""
                                val hdr = if (r.candidate.config.header.isNotBlank()) "${r.candidate.config.header}/" else ""
                                "• ${r.candidate.config.name} ($hdr${r.candidate.config.command}) = $v$u"
                            } + "\n\n${mode01Section}(Đã tự sao chép kết quả quét vào bộ nhớ tạm để bạn tiện dán gửi kiểm tra)"
                    }
                        tvTestResult.text = reportText
                        runCatching {
                            val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                            cm?.setPrimaryClip(android.content.ClipData.newPlainText("FadilObdScan", reportText))
                        }
                    } finally {
                        svc.setScanPaused(false)
                        btnScan.isEnabled = true
                        btnScan.text = "QUÉT PID ẨN TỰ ĐỘNG"
                    }
                }
            }
        }
        dialog.show()
    }

    private val sensorLiveValueViews = mutableMapOf<String, TextView>()
    private var sensorsTabBuilt = false
    private var tvSensorsOxproLive: TextView? = null

    private fun renderSensorsEncyclopediaTab() {
        val container = binding.llSensorsContainer
        if (sensorsTabBuilt && container.childCount > 0) {
            updateSensorsTabLiveValues()
            return
        }
        container.removeAllViews()
        sensorLiveValueViews.clear()
        val live = ObdForegroundService.activeInstance?.telemetry?.value
        val sensors = com.fadil.obdhud.obd.ObdSensorCatalog.allSensors
        val dp = resources.displayMetrics.density

        // Thẻ số liệu sống Canbus / MCU OXPRO ngay đầu Tab 2
        val oxproCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF0F292E.toInt())
            setPadding((10 * dp).toInt(), (8 * dp).toInt(), (10 * dp).toInt(), (8 * dp).toInt())
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.bottomMargin = (8 * dp).toInt()
            layoutParams = lp
        }
        val tvOxTitle = TextView(this).apply {
            text = "🔌 TÍN HIỆU THẬT TỪ CANBUS / MCU OXPRO (Đọc liên tục)"
            setTextColor(0xFF2DD4BF.toInt())
            textSize = 12.5f
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        val tvOxBody = TextView(this).apply {
            setTextColor(0xFFCCFBF1.toInt())
            textSize = 13f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(0, (4 * dp).toInt(), 0, 0)
        }
        tvSensorsOxproLive = tvOxBody
        oxproCard.addView(tvOxTitle)
        oxproCard.addView(tvOxBody)
        container.addView(oxproCard)

        com.fadil.obdhud.obd.SensorPollTier.values().forEach { tier ->
            val header = TextView(this).apply {
                text = "${tier.title}\n${tier.subtitle}"
                setTextColor(0xFFFBBF24.toInt())
                textSize = 13f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setPadding(0, (10 * dp).toInt(), 0, (6 * dp).toInt())
            }
            container.addView(header)

            sensors.filter { it.tier == tier }.forEach { s ->
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundColor(0xFF1E293B.toInt())
                    setPadding((10 * dp).toInt(), (8 * dp).toInt(), (10 * dp).toInt(), (8 * dp).toInt())
                    val lp = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    lp.bottomMargin = (6 * dp).toInt()
                    layoutParams = lp
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        val curLive = ObdForegroundService.activeInstance?.telemetry?.value
                        val curVal = s.valueProvider(curLive)
                        val curSt = s.statusProvider(curLive)
                        AlertDialog.Builder(this@SettingsActivity)
                            .setTitle("${s.name} [${s.pid}]")
                            .setMessage(
                                "Giá trị thực tế hiện tại: $curVal (${curSt.badge})\n" +
                                "Chu kỳ đọc: ${s.tier.title}\n" +
                                "${s.normalRange}\n\n" +
                                s.deepGuide
                            )
                            .setPositiveButton("Đã hiểu", null)
                            .show()
                    }
                }

                val topRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                }
                val tvTitle = TextView(this).apply {
                    text = "${s.name}  [${s.pid}]"
                    setTextColor(0xFFF8FAFC.toInt())
                    textSize = 13f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val tvVal = TextView(this).apply {
                    setBackgroundColor(0xFF0F172A.toInt())
                    setPadding((8 * dp).toInt(), (3 * dp).toInt(), (8 * dp).toInt(), (3 * dp).toInt())
                    textSize = 14f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                }
                sensorLiveValueViews[s.pid] = tvVal
                topRow.addView(tvTitle)
                topRow.addView(tvVal)
                card.addView(topRow)

                val tvRange = TextView(this).apply {
                    text = s.normalRange
                    setTextColor(0xFF7DD3FC.toInt())
                    textSize = 11.5f
                    setPadding(0, (3 * dp).toInt(), 0, 0)
                }
                card.addView(tvRange)

                val tvDesc = TextView(this).apply {
                    text = "${s.shortExplain}  (Chạm xem chi tiết ›)"
                    setTextColor(0xFFCBD5E1.toInt())
                    textSize = 11.5f
                    setPadding(0, (2 * dp).toInt(), 0, 0)
                }
                card.addView(tvDesc)

                container.addView(card)
            }
        }

        // ==================== CẨM NANG GIẢI THÍCH & CHẨN ĐOÁN NHANH ====================
        val guideHeader = TextView(this).apply {
            text = "📚 CẨM NANG GIẢI THÍCH & CHẨN ĐOÁN NHANH (${com.fadil.obdhud.obd.ObdSensorCatalog.diagnosticGuides.size} mục)\n" +
                "Chạm vào từng mục để đọc hướng dẫn chi tiết cách đọc số liệu & bắt bệnh sớm trên VinFast Fadil"
            setTextColor(0xFF38BDF8.toInt())
            textSize = 13f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(0, (16 * dp).toInt(), 0, (8 * dp).toInt())
        }
        container.addView(guideHeader)

        com.fadil.obdhud.obd.ObdSensorCatalog.diagnosticGuides.forEach { g ->
            val gCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(0xFF0F2942.toInt())
                setPadding((10 * dp).toInt(), (9 * dp).toInt(), (10 * dp).toInt(), (9 * dp).toInt())
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.bottomMargin = (6 * dp).toInt()
                layoutParams = lp
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    AlertDialog.Builder(this@SettingsActivity)
                        .setTitle("${g.icon} ${g.title}")
                        .setMessage(g.body)
                        .setPositiveButton("Đã hiểu", null)
                        .show()
                }
            }
            val tvGTitle = TextView(this).apply {
                text = "${g.icon} ${g.title}"
                setTextColor(0xFFF8FAFC.toInt())
                textSize = 13f
                setTypeface(null, android.graphics.Typeface.BOLD)
            }
            val tvGSub = TextView(this).apply {
                text = "${g.subtitle}  (Chạm đọc chi tiết ›)"
                setTextColor(0xFF93C5FD.toInt())
                textSize = 11.5f
                setPadding(0, (2 * dp).toInt(), 0, 0)
            }
            gCard.addView(tvGTitle)
            gCard.addView(tvGSub)
            container.addView(gCard)
        }

        sensorsTabBuilt = true
        updateSensorsTabLiveValues()
    }

    private fun updateSensorsTabLiveValues() {
        if (!sensorsTabBuilt) {
            renderSensorsEncyclopediaTab()
            return
        }
        val live = ObdForegroundService.activeInstance?.telemetry?.value
        val sensors = com.fadil.obdhud.obd.ObdSensorCatalog.allSensors
        var activeCount = 0
        var warnCount = 0
        sensors.forEach { s ->
            val valStr = s.valueProvider(live)
            val st = s.statusProvider(live)
            if (valStr != "--") activeCount++
            if (st == com.fadil.obdhud.obd.SensorHealthStatus.WARN || st == com.fadil.obdhud.obd.SensorHealthStatus.DANGER) {
                warnCount++
            }
            sensorLiveValueViews[s.pid]?.let { tv ->
                tv.text = if (valStr == "--") "-- • Chờ Vgate" else "$valStr • ${st.badge}"
                tv.setTextColor(st.colorInt)
            }
        }
        val connState = ObdForegroundService.activeInstance?.connectionState?.value
        val connTxt = when (connState) {
            com.fadil.obdhud.data.ConnectionState.CONNECTED -> "🟢 Vgate đang kết nối (cập nhật từng giây)"
            com.fadil.obdhud.data.ConnectionState.DEMO -> "🔵 Chế độ Demo (cập nhật từng giây)"
            else -> "⚪ Chưa kết nối Vgate (số liệu thực tế sẽ tự hiện ngay khi Vgate kết nối)"
        }
        binding.tvSensorsSummary.text =
            "$connTxt\n" +
            "📊 Đang có số thực tế: $activeCount/${sensors.size} cảm biến • Cần lưu ý: $warnCount • Chạm từng thẻ xem chi tiết."

        val vOxpro = com.fadil.obdhud.obd.FytSyuCanbusBridge.getFreshBatteryVolt()
            ?.let { String.format(java.util.Locale.US, "%.1fV", it) } ?: "--"
        val illTxt = when (com.fadil.obdhud.obd.FytSyuCanbusBridge.getFreshHeadlightsOn()) {
            true -> "Đang BẬT"
            false -> "Đang tắt"
            null -> "--"
        }
        val doorTxt = when {
            !com.fadil.obdhud.obd.FytSyuCanbusBridge.hasDoorUpdate -> "Đóng kín"
            com.fadil.obdhud.obd.FytSyuCanbusBridge.anyDoorOpen == true -> "Mở: ${com.fadil.obdhud.obd.FytSyuCanbusBridge.buildOpenDoorsSummary()}"
            else -> "Đóng kín"
        }
        val ambTxt = com.fadil.obdhud.obd.FytSyuCanbusBridge.liveCanbusAmbientTempC?.let { "${it}%" } ?: "--"
        val volTxt = com.fadil.obdhud.obd.FytSyuCanbusBridge.liveMcuVolume?.let { "$it/36" } ?: "--"
        tvSensorsOxproLive?.text = "⚡ Điện áp: $vOxpro  •  🌡️ Ngoài trời: $ambTxt  •  💡 Đèn pha: $illTxt  •  🚪 Cửa: $doorTxt  •  🔊 Loa: $volTxt"
    }

    private fun launchDeepOxproCanbusScan() {
        val steps = listOf(
            "Gạt xi-nhan trái" to "Gạt cần xi-nhan sang trái cho đèn nháy 2-3 nhịp rồi trả về (đã lọc sạch nhiễu nền).",
            "Gạt xi-nhan phải" to "Gạt cần xi-nhan sang phải cho đèn nháy 2-3 nhịp rồi trả về.",
            "Cắm dây an toàn ghế lái" to "Cài chốt dây an toàn bên ghế lái vào khóa (đã lọc sạch nhiễu nền, app sẽ đứng im nếu xe không có tín hiệu).",
            "Tháo dây an toàn ghế lái" to "Bấm nút đỏ rút dây an toàn ghế lái ra.",
            "Kéo phanh tay" to "Kéo phanh tay lên (nếu đang kéo sẵn thì hạ xuống rồi kéo lại).",
            "Hạ phanh tay" to "Hạ hết phanh tay xuống.",
            "Vào số lùi (R)" to "Đạp phanh và gạt cần số sang R (rồi về lại P sau khi app báo).",
            "Đánh nhẹ vô lăng" to "Xoay vô lăng sang trái hoặc phải khoảng 1/4 vòng."
        )

        val results = mutableListOf<Pair<String, String>>()
        var currentIndex = 0
        var finished = false
        var ready = false

        val dlg = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("🔌 Quét từng bước Canbus OXPRO")
            .setMessage("⏳ Đang khởi động và học nền lọc nhiễu (2 giây — anh tạm chưa thao tác vội)...")
            .setCancelable(false)
            .setPositiveButton("Không có / Chuyển bước ›", null)
            .setNeutralButton("Xem kết quả ngay", null)
            .setNegativeButton("Hủy", null)
            .create()

        fun finishAndShowReport(cancelled: Boolean) {
            if (finished) return
            finished = true
            runCatching { dlg.dismiss() }
            keyTestExecutor.execute {
                val footer = runCatching {
                    com.fadil.obdhud.obd.FytSyuCanbusBridge.stopInteractiveCanbusSession()
                }.getOrDefault("")
                if (cancelled) return@execute
                val report = buildString {
                    appendLine("=== KẾT QUẢ QUÉT TỪNG BƯỚC CANBUS OXPRO ===")
                    if (results.isEmpty()) {
                        appendLine("Chưa thực hiện bước thao tác nào.")
                    } else {
                        results.forEachIndexed { idx, (stepName, outcome) ->
                            appendLine("${idx + 1}. $stepName: $outcome")
                        }
                    }
                    appendLine()
                    append(footer)
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                    cm?.setPrimaryClip(android.content.ClipData.newPlainText("oxpro_canbus_steps", report))
                    Toast.makeText(this, "Đã tự sao chép kết quả Quét từng bước Canbus!", Toast.LENGTH_SHORT).show()

                    androidx.appcompat.app.AlertDialog.Builder(this)
                        .setTitle("🔌 Báo cáo Quét từng bước Canbus")
                        .setMessage(report)
                        .setPositiveButton("Sao chép lại") { _, _ ->
                            cm?.setPrimaryClip(android.content.ClipData.newPlainText("oxpro_canbus_steps", report))
                            Toast.makeText(this, "Đã sao chép báo cáo!", Toast.LENGTH_SHORT).show()
                        }
                        .setNeutralButton("Quét lại từ đầu") { _, _ ->
                            launchDeepOxproCanbusScan()
                        }
                        .setNegativeButton("Đóng", null)
                        .show()
                }
            }
        }

        fun showStep(index: Int) {
            if (finished || isFinishing || isDestroyed) return
            if (index >= steps.size) {
                finishAndShowReport(cancelled = false)
                return
            }
            currentIndex = index
            val st = steps[index]
            dlg.setTitle("🔌 Bước ${index + 1}/${steps.size}: ${st.first}")
            dlg.setMessage(
                "👉 THAO TÁC NGAY: ${st.first}\n" +
                "• Chi tiết: ${st.second}\n\n" +
                "⏳ Đang chờ tín hiệu Canbus (không giới hạn thời gian)...\n" +
                "• Nếu app bắt được tín hiệu sẽ tự báo và chuyển bước.\n" +
                "• Nếu anh làm thử mà xe không có tín hiệu, hãy bấm [Không có / Chuyển bước ›]."
            )
            dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)?.isEnabled = true
            dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEUTRAL)?.isEnabled = true
            com.fadil.obdhud.obd.FytSyuCanbusBridge.armInteractiveStep()
        }

        dlg.show()
        dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)?.isEnabled = false
        dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEUTRAL)?.isEnabled = false

        dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            if (!ready || finished) return@setOnClickListener
            val st = steps[currentIndex]
            results.add(st.first to "❌ Không bắt được tín hiệu (bỏ qua)")
            showStep(currentIndex + 1)
        }
        dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
            if (finished) return@setOnClickListener
            finishAndShowReport(cancelled = false)
        }
        dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)?.setOnClickListener {
            finishAndShowReport(cancelled = true)
        }

        keyTestExecutor.execute {
            com.fadil.obdhud.obd.FytSyuCanbusBridge.startInteractiveCanbusSession(
                context = applicationContext,
                onStatus = { status ->
                    runOnUiThread {
                        if (!finished && dlg.isShowing) dlg.setMessage(status)
                    }
                },
                onReady = { ok, note ->
                    runOnUiThread {
                        if (finished || isFinishing || isDestroyed) return@runOnUiThread
                        if (!ok) {
                            dlg.setMessage("❌ $note")
                            dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)?.text = "Đóng"
                            return@runOnUiThread
                        }
                        ready = true
                        Toast.makeText(this, note, Toast.LENGTH_SHORT).show()
                        showStep(0)
                    }
                },
                onStepSignal = { changes ->
                    runOnUiThread {
                        if (finished || isFinishing || isDestroyed || currentIndex >= steps.size) return@runOnUiThread
                        val st = steps[currentIndex]
                        val joined = changes.take(4).joinToString(" ; ")
                        results.add(st.first to "✅ $joined")
                        dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)?.isEnabled = false
                        dlg.setMessage(
                            "✅ ĐÃ BẮT ĐƯỢC: ${st.first}!\n\n" +
                            "• Mã bắt được:\n${changes.take(4).joinToString("\n") { "  - $it" }}\n\n" +
                            "⏭️ Đang tự động chuyển sang bước tiếp theo..."
                        )
                        Toast.makeText(this, "✅ Bắt được [${st.first}]!", Toast.LENGTH_SHORT).show()
                        binding.root.postDelayed({
                            if (!finished && !isFinishing && !isDestroyed) {
                                showStep(currentIndex + 1)
                            }
                        }, 1300L)
                    }
                }
            )
        }
    }

    private fun launchOfficialSyuCanbusTableDump() {
        val dlg = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("📖 Đọc bảng mã gốc com.syu.canbus")
            .setMessage("⏳ Đang đọc trực tiếp danh sách hằng số U_* từ gói hệ thống com.syu.canbus trên đầu OXPRO...")
            .setCancelable(false)
            .create()
        dlg.show()

        keyTestExecutor.execute {
            val report = runCatching {
                com.fadil.obdhud.obd.FytSyuCanbusBridge.dumpOfficialSyuCanbusCodeTable(applicationContext)
            }.getOrElse { e ->
                "Lỗi đọc bảng mã com.syu.canbus: ${e.message}"
            }
            runOnUiThread {
                runCatching { dlg.dismiss() }
                if (isFinishing || isDestroyed) return@runOnUiThread
                val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                cm?.setPrimaryClip(android.content.ClipData.newPlainText("syu_canbus_table", report))
                Toast.makeText(this, "Đã lưu Download/Fadil_Canbus_Full_Dump.txt và sao chép trọn bảng mã gốc!", Toast.LENGTH_LONG).show()

                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle("📖 Bảng tên mã gốc com.syu.canbus")
                    .setMessage(report)
                    .setPositiveButton("Sao chép lại") { _, _ ->
                        cm?.setPrimaryClip(android.content.ClipData.newPlainText("syu_canbus_table", report))
                        Toast.makeText(this, "Đã sao chép bảng mã gốc!", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("Đóng", null)
                    .show()
            }
        }
    }
}
