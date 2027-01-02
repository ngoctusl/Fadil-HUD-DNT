package com.fadil.obdhud.service

import com.fadil.obdhud.assistant.OxproSystemController

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.BitmapFactory
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.fadil.obdhud.R
import com.fadil.obdhud.alert.SmoothMusicDuckController
import com.fadil.obdhud.alert.TtsAlertEngine
import com.fadil.obdhud.assistant.AmbientCompanionEngine
import com.fadil.obdhud.assistant.CarAppLauncher
import com.fadil.obdhud.assistant.CompanionMemoryStore
import com.fadil.obdhud.assistant.AlwaysOnVoiceWatcher
import com.fadil.obdhud.assistant.HeadlessVoiceAssistant
import com.fadil.obdhud.assistant.FadilMelodyHumEngine
import com.fadil.obdhud.assistant.GeminiLiveVoiceEngine
import com.fadil.obdhud.assistant.OfflineVietnameseBrain
import com.fadil.obdhud.assistant.SpeakerVoiceprintEngine
import com.fadil.obdhud.assistant.SpeakerVoiceprintStore
import com.fadil.obdhud.assistant.SystemAudioRefCapturer
import com.fadil.obdhud.assistant.VoiceConversationCoordinator
import android.media.AudioManager
import com.fadil.obdhud.assistant.FrozenZingHiddenPlayer
import com.fadil.obdhud.assistant.LocalVoiceCommandRouter
import com.fadil.obdhud.assistant.OnlineQuickLookupEngine
import com.fadil.obdhud.assistant.VoiceModelDownloader
import com.fadil.obdhud.data.AlertLevel
import com.fadil.obdhud.data.ConnectionState
import com.fadil.obdhud.data.DriveMood
import com.fadil.obdhud.data.CustomPidConfig
import com.fadil.obdhud.data.DtcScanResult
import com.fadil.obdhud.data.PrefsManager
import com.fadil.obdhud.data.TelemetryData
import com.fadil.obdhud.data.TripHistoryRepository
import com.fadil.obdhud.data.TripStats
import com.fadil.obdhud.dtc.DtcOfflineRepository
import com.fadil.obdhud.dtc.DtcParser
import com.fadil.obdhud.obd.DemoSimulator
import com.fadil.obdhud.obd.Elm327Manager
import com.fadil.obdhud.obd.PidParser
import com.fadil.obdhud.obd.EcuModuleProbe
import com.fadil.obdhud.obd.HiddenPidScanner
import com.fadil.obdhud.obd.PidScanResult
import com.fadil.obdhud.obd.TripCsvLogger
import com.fadil.obdhud.obd.GpsElevationTracker
import com.fadil.obdhud.obd.FytCanbusReverseDetector
import com.fadil.obdhud.obd.FytSyuCanbusBridge
import com.fadil.obdhud.obd.HeadUnitSensorHub
import com.fadil.obdhud.obd.SpeedAutoVolumeController
import com.fadil.obdhud.obd.TripTracker
import com.fadil.obdhud.overlay.EdgeLedOverlayController
import com.fadil.obdhud.overlay.FloatingOverlayController
import com.fadil.obdhud.ui.MainActivity
import com.fadil.obdhud.updater.AppUpdater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Calendar
import java.util.Locale

class ObdForegroundService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): ObdForegroundService = this@ObdForegroundService
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var prefs: PrefsManager
    private lateinit var ttsEngine: TtsAlertEngine
    private lateinit var smoothMusicDuckController: SmoothMusicDuckController
    private lateinit var overlayController: FloatingOverlayController
    private lateinit var edgeLedController: EdgeLedOverlayController
    private lateinit var elmManager: Elm327Manager
    private lateinit var dtcRepo: DtcOfflineRepository
    private val tripTracker = TripTracker()
    private lateinit var csvLogger: TripCsvLogger
    private var lastPersistedTripKm = 0.0
    private var lastSteepSlopeMs = 0L
    private lateinit var demoSimulator: DemoSimulator
    private lateinit var gpsTracker: GpsElevationTracker
    private lateinit var speedAutoVol: SpeedAutoVolumeController
    private lateinit var sensorHub: HeadUnitSensorHub
    private lateinit var reverseDetector: FytCanbusReverseDetector
    private lateinit var companionMemory: CompanionMemoryStore
    private lateinit var ambientCompanion: AmbientCompanionEngine
    private lateinit var headlessVoice: HeadlessVoiceAssistant
    private lateinit var voiceprintStore: SpeakerVoiceprintStore
    private lateinit var voiceCoordinator: VoiceConversationCoordinator
    private lateinit var alwaysOnVoiceWatcher: AlwaysOnVoiceWatcher
    private lateinit var geminiLiveEngine: GeminiLiveVoiceEngine
    private var audioRefCapturer: SystemAudioRefCapturer? = null
    @Volatile private var hasActiveMediaProjection: Boolean = false
    @Volatile private var showingPassiveListenCard = false
    private var wasOverlayBeforeReverse = false
    private var wasLedBeforeReverse = false
    private var contextMusicWakeElapsedMs = SystemClock.elapsedRealtime()
    private var lastContextMusicAttemptMs = 0L
    private var lastContextMusicTag = ""
    private var contextMusicStartedThisTrip = false
    private var contextMusicVariantCursor = 0
    @Volatile private var contextMusicLaunching = false
    private var powerReceiverRegistered = false
    private var pendingGreetingJob: Job? = null
    @Volatile private var pendingGreetingForceSuspend: Boolean = false
    @Volatile private var pendingGreetingSleptMs: Long = -1L

    private val powerSleepReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val isSleep = action == Intent.ACTION_SCREEN_OFF ||
                action == Intent.ACTION_POWER_DISCONNECTED ||
                action == Intent.ACTION_SHUTDOWN ||
                action == "com.syu.ms.acc_off" ||
                action == "com.syu.ms.power_off" ||
                action == "com.fyt.acc.off" ||
                action == "com.fyt.boot.ACCOFF" ||
                action == "com.android.fyt.acc.off" ||
                action == "android.intent.action.ACC_OFF"
            val isSwcVoice = action == "com.syu.ms.voice" ||
                action == "com.fyt.voice" ||
                action == "com.syu.voice.start" ||
                action == "com.car.voice" ||
                action == Intent.ACTION_VOICE_COMMAND
            if (isSwcVoice) {
                mainHandler.post { handlePushToTalkTrigger() }
                return
            }
            val isWake = action == Intent.ACTION_SCREEN_ON ||
                action == Intent.ACTION_USER_PRESENT ||
                action == Intent.ACTION_POWER_CONNECTED ||
                action == "com.syu.ms.acc_on" ||
                action == "com.syu.ms.power_on" ||
                action == "com.fyt.acc.on" ||
                action == "com.fyt.boot.ACCON" ||
                action == "com.android.fyt.acc.on" ||
                action == "android.intent.action.ACC_ON" ||
                action == "autochips.intent.action.QB_POWERON" ||
                action == "com.car.acc.on"

            if (isSleep) {
                val now = System.currentTimeMillis()
                // Bỏ qua nháy nguồn/sụt áp tức thời khi đề nổ (< 8s sau lúc mở khóa) để không hủy mất lời chào đang chờ phát
                val isTransientCrankBlink = (now - lastAccWakeMs) in 1L..8_000L &&
                    (action == Intent.ACTION_POWER_DISCONNECTED || action == Intent.ACTION_SCREEN_OFF)
                if (!isTransientCrankBlink) {
                    ttsEngine.onAccSleep()
                    if (::speedAutoVol.isInitialized) {
                        runCatching { speedAutoVol.restoreBaseline() }
                    }
                    contextMusicStartedThisTrip = false
                    lastContextMusicTag = ""
                    contextMusicWakeElapsedMs = SystemClock.elapsedRealtime()
                    if (edgeLedController.isShowing) {
                        mainHandler.post { edgeLedController.hide() }
                    }
                }
                val lat = gpsTracker.lastLat
                val lon = gpsTracker.lastLon
                if (lat != null && lon != null) {
                    prefs.lastParkedLat = lat
                    prefs.lastParkedLon = lon
                    prefs.lastParkedTimeMs = now
                }
                if (!demoSimulator.isRunning && _tripStats.value.distanceKm >= 0.5 && !tripSavedThisRun) {
                    finalizeAndShowGoodbyeCard(_tripStats.value, minDistanceKm = 0.5)
                }
            } else if (isWake) {
                handleAccWakeSequence()
            }
        }
    }

    private fun scheduleStartupOrAccGreeting(isAccWake: Boolean, fromSuspendJump: Boolean, sleptMsBeforeWake: Long) {
        if (fromSuspendJump) pendingGreetingForceSuspend = true
        if (sleptMsBeforeWake > pendingGreetingSleptMs) pendingGreetingSleptMs = sleptMsBeforeWake
        if (pendingGreetingJob?.isActive == true) {
            // Đã có lịch chào đang đếm ngược -> chỉ nâng cấp cờ ngủ sâu (nếu có), không tạo 2 coroutine tranh chấp
            return
        }
        pendingGreetingJob = serviceScope.launch {
            val greetDelayMs = prefs.startupGreetingDelaySec.coerceIn(0, 30) * 1000L
            if (greetDelayMs > 0L) kotlinx.coroutines.delay(greetDelayMs)
            val useForceSuspend = pendingGreetingForceSuspend
            val capturedSleptMs = pendingGreetingSleptMs
            pendingGreetingForceSuspend = false
            pendingGreetingSleptMs = -1L
            val spoken = if (isAccWake || useForceSuspend) {
                ttsEngine.onAccWake(
                    data = _telemetry.value,
                    forceAfterSuspend = useForceSuspend,
                    sleptMsBeforeWake = capturedSleptMs
                )
            } else {
                ttsEngine.triggerStandaloneStartupGreetingIfNeeded(_telemetry.value)
            }
            if (spoken && prefs.edgeLedEnabled) {
                edgeLedController.triggerWelcomeSweep()
            }
            kotlinx.coroutines.delay(2_500L)
            if (prefs.alwaysOnVoiceEnabled && !alwaysOnVoiceWatcher.isRunning()) {
                promoteForegroundMicIfNeeded()
                alwaysOnVoiceWatcher.start()
            }
        }
    }

    private fun handleAccWakeSequence(fromSuspendJump: Boolean = false) {
        // Tự khôi phục kết nối cầu IPC Canbus/MCU FYT & Dịch vụ Trợ năng nếu bị đầu OXPRO tắt sau ngủ sâu S3
        runCatching { FytSyuCanbusBridge.connect(this) }
        serviceScope.launch(Dispatchers.IO) {
            runCatching { OxproSystemController.tryAutoRestoreAccessibility(applicationContext) }
        }
        val now = System.currentTimeMillis()
        val sleptSnapshotMs = ttsEngine.peekElapsedSinceAccSleep(now)
        if (now - lastAccWakeMs < 8_000L) {
            // Nếu phát hiện ngủ sâu S3 ngay sau ACTION_SCREEN_ON trong vòng 8 giây -> vẫn nâng cấp cờ cho lịch chào đang chờ!
            if (fromSuspendJump) {
                pendingGreetingForceSuspend = true
                if (pendingGreetingJob?.isActive != true) {
                    scheduleStartupOrAccGreeting(isAccWake = true, fromSuspendJump = true, sleptMsBeforeWake = sleptSnapshotMs)
                }
            }
            return
        }
        lastAccWakeMs = now
        tripSavedThisRun = false
        if (prefs.autoStartOnBoot && prefs.silentAutoStartHideUi) {
            mainHandler.post { onAccWakeAutoHideUi?.invoke() }
        }
        applyAutoNightMoodIfEnabled()
        serviceScope.launch(Dispatchers.Default) {
            while (true) {
                kotlinx.coroutines.delay(5_000L)
                if (prefs.contextAutoMusicEnabled && !demoSimulator.isRunning) {
                    val isPoorWeather = OnlineQuickLookupEngine.getPoorVisibilityWeatherLabel() != null
                    maybeAutoPlayContextMusic(_telemetry.value, isPoorWeather)
                }
            }
        }
        if (!overlayController.isShowing) overlayController.show()
        if (prefs.edgeLedEnabled && !edgeLedController.isShowing) edgeLedController.show()
        if (prefs.autoConnectOnLaunch && !demoSimulator.isRunning) {
            elmManager.start()
        }
        // Chờ theo thời gian cài đặt (mặc định 5s) cho đầu OXPRO ổn định rồi mới phát lời chào
        VoiceModelDownloader.ensureModelsAsync(this, serviceScope) {
            alwaysOnVoiceWatcher.reloadOnnxModels()
        }
        CarAppLauncher.invalidateAppCache()
        OnlineQuickLookupEngine.prefetchWeatherContextAsync(this, serviceScope)
        scheduleStartupOrAccGreeting(isAccWake = true, fromSuspendJump = fromSuspendJump, sleptMsBeforeWake = sleptSnapshotMs)
    }
    private var lastKnownDtcCount = 0
    private lateinit var tripHistoryRepo: TripHistoryRepository
    private var tripSavedThisRun = false

    private val _telemetry = MutableStateFlow(TelemetryData())
    val telemetry: StateFlow<TelemetryData> = _telemetry.asStateFlow()

    private val _tripStats = MutableStateFlow(TripStats())
    val tripStats: StateFlow<TripStats> = _tripStats.asStateFlow()

    private val _effectiveConnState = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connectionState: StateFlow<ConnectionState> = _effectiveConnState.asStateFlow()

    val statusDetail: StateFlow<String>
        get() = elmManager.statusDetail

    private var lastNotificationUpdateMs = 0L
    private var lastNotificationText: String = ""
    private val notificationLargeIcon by lazy {
        runCatching { BitmapFactory.decodeResource(resources, R.drawable.ic_fadil_brand_logo) }.getOrNull()
    }
    private var lastNightMoodCheckMs = 0L

    override fun onCreate() {
        super.onCreate()
        com.fadil.obdhud.data.SharedHttpClient.initCache(this)
        isRunning = true
        activeInstance = this
        mainHandler.postDelayed({
            if (prefs.autoCheckAccessibilityEnabled && !com.fadil.obdhud.assistant.OxproSystemController.isAccessibilityEnabled(this)) {
                val now = System.currentTimeMillis()
                if (now - lastAutoAccCheckPromptMs >= 300_000L) {
                    lastAutoAccCheckPromptMs = now
                    runCatching {
                        android.widget.Toast.makeText(
                            this,
                            "⚠️ Quyền Trợ năng đang tắt — mở thẳng Cài đặt để bật lại Fadil HUD - DNT",
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                        val i = Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        startActivity(i)
                    }
                }
            }
        }, 2_500L)
        serviceScope.launch(Dispatchers.IO) {
            runCatching { OxproSystemController.tryAutoRestoreAccessibility(applicationContext) }
        }
        mainHandler.postDelayed({
            if (isRunning) {
                com.fadil.obdhud.diagnostics.RuntimeHealthMonitor.flushPendingBugReportsIfOnline(this)
            }
        }, 12_000L)
        prefs = PrefsManager(this).apply { ensureCleanVoiceDefaultsV35522() }
        tripTracker.attachPersistence(this)
        _tripStats.value = _tripStats.value.copy(alertLog = tripTracker.getAlertHistory())
        ttsEngine = TtsAlertEngine(this, prefs).apply {
            onAlertSpoken = { msg, urgent ->
                val tag = if (urgent) "🚨 [Khẩn]" else "🔊 [Báo thoại]"
                tripTracker.recordAlertEvent("$tag $msg")
                _tripStats.value = _tripStats.value.copy(alertLog = tripTracker.getAlertHistory())
            }
        }
        smoothMusicDuckController = SmoothMusicDuckController(this, prefs)
        overlayController = FloatingOverlayController(this, prefs).apply {
            onStopSpeakingRequested = {
                ttsEngine.stopSpeaking()
                if (::geminiLiveEngine.isInitialized) geminiLiveEngine.stopSpeaking()
                if (::headlessVoice.isInitialized) headlessVoice.onExternalBargeIn()
            }
        }
        headlessVoice = HeadlessVoiceAssistant(
            context = this,
            telemetryProvider = { _telemetry.value },
            tripStatsProvider = { _tripStats.value },
            onSpeak = { text, queueAdd -> ttsEngine.speak(text, force = true, queueAdd = queueAdd) },
            onVoiceUiUpdate = { header, body, listening, dur ->
                if (!listening) showingPassiveListenCard = false
                mainHandler.post {
                    if (!listening) showingPassiveListenCard = false
                    overlayController.showVoiceCard(header, body, listening, dur)
                }
            },
            onVoiceUiClear = {
                mainHandler.post {
                    if (!overlayController.hasActiveReplyCard()) {
                        showingPassiveListenCard = false
                        overlayController.clearVoiceCard()
                    }
                }
            },
            onPauseAmbientMic = { paused -> ambientCompanion.setPausedForVoice(paused || prefs.alwaysOnVoiceEnabled) },
            onActiveListeningChanged = { active ->
                if (::alwaysOnVoiceWatcher.isInitialized) {
                    alwaysOnVoiceWatcher.setPausedForActiveVoice(active)
                }
            },
            onManualMicStateChanged = { manualState ->
                mainHandler.post {
                    val effective = manualState ?: if (::alwaysOnVoiceWatcher.isInitialized) {
                        alwaysOnVoiceWatcher.currentMicState
                    } else {
                        AlwaysOnVoiceWatcher.MicVisualState.OFF
                    }
                    overlayController.updateMicState(effective)
                }
            },
            onMicLevelChanged = { lvl ->
                mainHandler.post { overlayController.updateMicLevel(lvl) }
            },
            onTryGeminiLiveTurn = { spokenText, speakerName, telSnap, tripSnap ->
                if (::geminiLiveEngine.isInitialized) {
                    geminiLiveEngine.sendTurnWithCarContext(spokenText, speakerName, telSnap, tripSnap)
                } else {
                    false
                }
            }
        )
        edgeLedController = EdgeLedOverlayController(this, prefs).apply {
            onAudioPulse = { energy, beat ->
                overlayController.updateMusicPulse(energy, beat)
            }
        }
        dtcRepo = DtcOfflineRepository(this)
        csvLogger = TripCsvLogger(this)
        tripHistoryRepo = TripHistoryRepository(this)
        if (prefs.csvLoggingEnabled) csvLogger.startNewTrip()
        elmManager = Elm327Manager(
            context = this,
            prefs = prefs,
            onTelemetryUpdated = { raw -> processTelemetry(raw) },
            onNewActiveDtcDetected = { milOn, codes ->
                val who = prefs.resolveActiveOwnerName(this)
                if (codes.isNotEmpty()) {
                    val primary = dtcRepo.lookup(codes.first())
                    val extra = if (codes.size > 1) " (kèm ${codes.size - 1} mã khác: ${codes.drop(1).joinToString(", ")})" else ""
                    val title = "Đèn Check Engine báo lỗi ${primary.code}: ${primary.titleVi}$extra"
                    val detail = "${primary.descriptionVi} ${primary.actionVi} Khả năng chạy tiếp: ${primary.canDriveVi}."
                    OfflineVietnameseBrain.recordCarHealthSymptom(title, detail)
                    val actionTip = primary.actionVi.ifBlank { primary.canDriveVi }
                    val spoken = "$who ơi, đèn Check Engine vừa phát hiện mã lỗi ${primary.code}, ${primary.titleVi}. $actionTip"
                    mainHandler.post {
                        overlayController.showVoiceCard("⚠️ Cảnh báo mã lỗi ${primary.code}", "${primary.titleVi} • ${primary.canDriveVi}", false, 11_000L)
                        ttsEngine.speak(spoken)
                    }
                } else if (milOn) {
                    OfflineVietnameseBrain.recordCarHealthSymptom(
                        "Đèn Check Engine vừa sáng",
                        "ECU báo đèn MIL bật sáng nhưng chưa trả mã Mode 03. Nên kiểm tra nắp bình xăng và quét lỗi chi tiết khi dừng xe."
                    )
                    mainHandler.post {
                        ttsEngine.speak("$who ơi, đèn Check Engine trên xe vừa bật sáng, lúc nào tiện $who dừng xe mở mục quét lỗi để em đọc kỹ hơn nhé!")
                    }
                }
            }
        )
        demoSimulator = DemoSimulator { raw -> processTelemetry(raw) }
        gpsTracker = GpsElevationTracker(this)
        speedAutoVol = SpeedAutoVolumeController(this, prefs)
        sensorHub = HeadUnitSensorHub(this)
        reverseDetector = FytCanbusReverseDetector(this) { inReverse ->
            if (!prefs.reverseAutoHideEnabled) return@FytCanbusReverseDetector
            if (inReverse) {
                wasOverlayBeforeReverse = overlayController.isShowing
                wasLedBeforeReverse = edgeLedController.isShowing
                if (wasOverlayBeforeReverse) overlayController.hide()
                if (wasLedBeforeReverse) edgeLedController.hide()
            } else {
                if (wasOverlayBeforeReverse) overlayController.show()
                if (wasLedBeforeReverse && prefs.edgeLedEnabled) edgeLedController.show()
                wasOverlayBeforeReverse = false
                wasLedBeforeReverse = false
            }
        }
        gpsTracker.start()
        sensorHub.start()
        reverseDetector.start()
        FytSyuCanbusBridge.connect(this)
        companionMemory = CompanionMemoryStore(this)
        ambientCompanion = AmbientCompanionEngine(this, prefs, companionMemory) { msg ->
            OfflineVietnameseBrain.recordProactiveAssistantTurn(msg, "", applicationContext)
            if (::voiceCoordinator.isInitialized) {
                voiceCoordinator.notifyProactiveAssistantSpoke()
            }
            ttsEngine.speak(msg)
            mainHandler.post {
                overlayController.showVoiceCard("💬 Fadil đồng hành", msg, false, 6_500L)
            }
        }
        voiceprintStore = SpeakerVoiceprintStore(this)
        voiceCoordinator = VoiceConversationCoordinator(
            prefs = prefs,
            voiceprintStore = voiceprintStore,
            onSpeak = { text, queueAdd -> ttsEngine.speak(text, force = true, queueAdd = queueAdd) },
            onUiUpdate = { header, body, dur ->
                mainHandler.post { overlayController.showVoiceCard(header, body, false, dur) }
            },
            onRouteToAssistant = { spokenText, speakerName, isAutoTriggered ->
                headlessVoice.processUnifiedUtterance(spokenText, speakerName, isAutoTriggered)
            },
            isSelfEchoCheck = { heard ->
                ttsEngine.isLikelySelfEcho(heard) ||
                    (::geminiLiveEngine.isInitialized && geminiLiveEngine.isLikelySelfEcho(heard))
            },
            isTtsSpeakingCheck = {
                ttsEngine.isSpeakingNow ||
                    (::geminiLiveEngine.isInitialized && geminiLiveEngine.isSpeakingNow) ||
                    FadilMelodyHumEngine.isHumming
            },
            onInterruptTts = {
                FadilMelodyHumEngine.stop()
                ttsEngine.stopSpeakingByBargeIn()
                if (::geminiLiveEngine.isInitialized) geminiLiveEngine.stopSpeaking()
                alwaysOnVoiceWatcher.notifyExternalInterruptAccepted()
                voiceCoordinator.notifyBargeInTriggered()
                mainHandler.post { headlessVoice.onExternalBargeIn() }
            }
        )
        alwaysOnVoiceWatcher = AlwaysOnVoiceWatcher(
            context = this,
            prefs = prefs,
            voiceprintStore = voiceprintStore,
            scope = serviceScope,
            onBargeInInterrupt = {
                FadilMelodyHumEngine.stop()
                // Dừng TTS & Gemini Live đồng bộ, mở ngay cửa sổ hội thoại nối tiếp
                ttsEngine.stopSpeakingByBargeIn()
                if (::geminiLiveEngine.isInitialized) geminiLiveEngine.stopSpeaking()
                voiceCoordinator.notifyBargeInTriggered()
                mainHandler.post {
                    headlessVoice.onExternalBargeIn()
                    val owner = prefs.resolveActiveOwnerName(this@ObdForegroundService)
                    val self = PrefsManager.selfPronounFor(owner)
                    showingPassiveListenCard = true
                    overlayController.showVoiceCard("🎤 Đang nghe $owner...", "Dạ $self dừng đọc rồi, $owner nói tiếp đi ạ!", true, 12_000L)
                }
            },
            onUnifiedUtterance = { spokenText, sample, match, isMusicPlaying, capturedDuringTts ->
                val cleanHeard = spokenText.trim()
                if (cleanHeard.isNotBlank()) {
                    showingPassiveListenCard = false
                    val speakerLabel = match.profile?.name?.trim()?.takeIf { it.isNotBlank() }
                    val header = if (speakerLabel != null) "🗣️ Nghe được ($speakerLabel)" else "🗣️ Nghe được"
                    mainHandler.post {
                        overlayController.showVoiceCard(header, "“$cleanHeard”", false, 3_800L)
                    }
                }
                val handled = voiceCoordinator.onUnifiedUtterance(
                    spokenRaw = spokenText,
                    sample = sample,
                    match = match,
                    isMusicPlaying = isMusicPlaying,
                    capturedDuringTts = capturedDuringTts
                )
                if (handled) {
                    showingPassiveListenCard = false
                    ambientCompanion.notifyConversationActivity()
                } else if (!capturedDuringTts) {
                    showingPassiveListenCard = false
                    mainHandler.post {
                        overlayController.clearVoiceCard()
                    }
                }
            },
            onLegacySpeakerDetected = { speakerName, newlyEnrolledName ->
                showingPassiveListenCard = false
                headlessVoice.startAutoDetectedListen(speakerName, newlyEnrolledName)
            },
            onMicStateChanged = { micState ->
                mainHandler.post {
                    overlayController.updateMicState(micState)
                    val owner = prefs.resolveActiveOwnerName(this@ObdForegroundService)
                    val self = PrefsManager.selfPronounFor(owner)
                    val passiveCardBlocked = prefs.steeringWheelPttOnlyEnabled ||
                        (::headlessVoice.isInitialized && headlessVoice.isListeningNow()) ||
                        overlayController.hasActiveReplyCard()
                    when (micState) {
                        AlwaysOnVoiceWatcher.MicVisualState.LISTENING -> {
                            smoothMusicDuckController.onHumanVoiceDetected()
                            if (!passiveCardBlocked) {
                                showingPassiveListenCard = true
                                overlayController.showVoiceCard("🎤 Đang nghe $owner...", "$owner cứ nói tự nhiên, $self đang lắng nghe...", true, 12_000L)
                            }
                        }
                        AlwaysOnVoiceWatcher.MicVisualState.ACTIVE_MIC -> {
                            smoothMusicDuckController.onHumanVoiceDetected()
                            if (!passiveCardBlocked) {
                                showingPassiveListenCard = true
                                overlayController.showVoiceCard("🎙️ Đang nhận diện...", "Đang xử lý câu nói của $owner...", true, 8_000L)
                            }
                        }
                        AlwaysOnVoiceWatcher.MicVisualState.STANDBY,
                        AlwaysOnVoiceWatcher.MicVisualState.DISCONNECTED,
                        AlwaysOnVoiceWatcher.MicVisualState.OFF -> {
                            smoothMusicDuckController.onHumanVoiceEnded()
                            if (showingPassiveListenCard) {
                                showingPassiveListenCard = false
                                if (!overlayController.hasActiveReplyCard()) {
                                    overlayController.clearVoiceCard()
                                }
                            }
                        }
                    }
                }
            },
            onMicLevelChanged = { lvl ->
                mainHandler.post { overlayController.updateMicLevel(lvl) }
            },
            onVoicePcmFrame = { pcm, len, rms, floor ->
                edgeLedController.feedVoicePcm(pcm, len, rms, floor)
                val inRev = ::reverseDetector.isInitialized && reverseDetector.isInReverse
                ambientCompanion.onExternalPcmFrame(pcm, len, rms, floor, isReversing = inRev)
            },
            onCabinRmsSample = { rms ->
                ambientCompanion.onExternalRmsSample(rms)
            },
            onUnclearUtterance = { rawFragment, voicedFrames ->
                voiceCoordinator.onUnclearUtterance(rawFragment, voicedFrames)
            },
            onEarlyVoiceOnset = { smoothMusicDuckController.onEarlyVoiceOnset() }
        )
        ttsEngine.onTtsSpeakingChanged = { speaking ->
            ambientCompanion.setPausedForVoice(speaking || prefs.alwaysOnVoiceEnabled)
            ambientCompanion.setVoiceTurnActive(speaking)
            alwaysOnVoiceWatcher.setPausedForTts(speaking || FadilMelodyHumEngine.isHumming)
            if (!speaking) {
                voiceCoordinator.notifyAssistantSpeechEnded()
                headlessVoice.onTtsSpeechFinished()
                // Nếu trong lúc đọc có câu hỏi có nghĩa được xếp hàng -> trả lời nối tiếp mượt sau 260ms nghỉ lấy hơi
                val queued = voiceCoordinator.consumeQueuedFollowUp()
                if (queued != null) {
                    val (followUpText, followUpSpeaker) = queued
                    mainHandler.postDelayed({
                        if (!ttsEngine.isSpeakingNow) {
                            overlayController.showVoiceCard("🗣️ Nối tiếp câu hỏi của $followUpSpeaker", "“$followUpText”", false, 3_500L)
                            headlessVoice.processUnifiedUtterance(followUpText, followUpSpeaker, false)
                        }
                    }, 260L)
                }
            }
        }
        FadilMelodyHumEngine.onHummingStateChanged = { humming ->
            alwaysOnVoiceWatcher.setPausedForTts(humming || ttsEngine.isSpeakingNow)
        }
        FadilMelodyHumEngine.onVisualizerPcm = { pcm, len, rms ->
            edgeLedController.feedVoicePcm(pcm, len, rms, 110f)
        }
        geminiLiveEngine = GeminiLiveVoiceEngine(
            context = this,
            prefs = prefs,
            telemetryProvider = { _telemetry.value },
            tripStatsProvider = { _tripStats.value },
            onSpeakingChanged = { speaking ->
                ambientCompanion.setPausedForVoice(speaking || prefs.alwaysOnVoiceEnabled)
                ambientCompanion.setVoiceTurnActive(speaking)
                alwaysOnVoiceWatcher.setPausedForTts(speaking || ttsEngine.isSpeakingNow || FadilMelodyHumEngine.isHumming)
                if (!speaking) {
                    voiceCoordinator.notifyAssistantSpeechEnded()
                    headlessVoice.onTtsSpeechFinished()
                    val queued = voiceCoordinator.consumeQueuedFollowUp()
                    if (queued != null) {
                        val (followUpText, followUpSpeaker) = queued
                        mainHandler.postDelayed({
                            if (!ttsEngine.isSpeakingNow && !geminiLiveEngine.isSpeakingNow) {
                                overlayController.showVoiceCard("🗣️ Nối tiếp câu hỏi của $followUpSpeaker", "“$followUpText”", false, 3_500L)
                                headlessVoice.processUnifiedUtterance(followUpText, followUpSpeaker, false)
                            }
                        }, 260L)
                    }
                }
            },
            onTranscriptUpdate = { header, body, dur ->
                mainHandler.post { overlayController.showVoiceCard(header, body, false, dur) }
            },
            onVisualizerPcm = { pcm, len, rms ->
                edgeLedController.feedVoicePcm(pcm, len, rms, 120f)
            },
            onTurnCompleted = { userText, assistantText, speakerName ->
                OfflineVietnameseBrain.recordExternalTurn(userText, assistantText, speakerName, applicationContext)
            },
            onTurnFallback = { userText, speakerName, _ ->
                if (::headlessVoice.isInitialized) {
                    headlessVoice.fallbackFromGeminiLive(userText, speakerName)
                }
            },
            onSpeakTextFallback = { text ->
                mainHandler.post { ttsEngine.speak(text, force = true, queueAdd = false) }
            }
        )
        ttsEngine.onTrySpeakViaGeminiLive = { text, onFallback ->
            if (::geminiLiveEngine.isInitialized) {
                geminiLiveEngine.speakVerbatimViaGemini4Live(text, onFallback)
            } else {
                false
            }
        }
        geminiLiveEngine.startIfEnabled()
        if (prefs.alwaysOnVoiceEnabled && !prefs.steeringWheelPttOnlyEnabled) {
            ambientCompanion.setPausedForVoice(true)
        } else {
            ambientCompanion.start()
        }
        applyAutoNightMoodIfEnabled()
        runCatching {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
                addAction(Intent.ACTION_SHUTDOWN)
                addAction("com.syu.ms.acc_off")
                addAction("com.syu.ms.power_off")
                addAction("com.fyt.acc.off")
                addAction("com.fyt.boot.ACCOFF")
                addAction("com.android.fyt.acc.off")
                addAction("android.intent.action.ACC_OFF")
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction("com.syu.ms.acc_on")
                addAction("com.syu.ms.power_on")
                addAction("com.fyt.acc.on")
                addAction("com.fyt.boot.ACCON")
                addAction("com.android.fyt.acc.on")
                addAction("android.intent.action.ACC_ON")
                addAction("autochips.intent.action.QB_POWERON")
                addAction("com.car.acc.on")
                addAction("com.syu.ms.voice")
                addAction("com.fyt.voice")
                addAction("com.syu.voice.start")
                addAction("com.car.voice")
                addAction(Intent.ACTION_VOICE_COMMAND)
            }
            ContextCompat.registerReceiver(this, powerSleepReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
            powerReceiverRegistered = true
        }

        createNotificationChannel()
        startForegroundSafe(buildNotification("Đang khởi động dịch vụ OBD2..."))
        AppUpdater.schedulePeriodicBackgroundCheck(this)
        AppUpdater.checkInBackgroundIfDue(this)

        VoiceModelDownloader.ensureModelsAsync(this, serviceScope) {
            alwaysOnVoiceWatcher.reloadOnnxModels()
        }
        // Khởi động mic rảnh tay ngay khi mở dịch vụ để hiển thị đúng màu trạng thái & tránh chờ 12.5s
        if (prefs.alwaysOnVoiceEnabled && !prefs.steeringWheelPttOnlyEnabled) {
            alwaysOnVoiceWatcher.start()
        } else {
            overlayController.updateMicState(AlwaysOnVoiceWatcher.MicVisualState.OFF)
        }
        OnlineQuickLookupEngine.prefetchWeatherContextAsync(this, serviceScope)
        scheduleStartupOrAccGreeting(isAccWake = false, fromSuspendJump = false, sleptMsBeforeWake = -1L)

        // Vòng lặp thông minh OXPRO (1 giây/lần) + watchdog chống rớt mic chạy nền + phát hiện tỉnh dậy từ ngủ sâu ACC S3
        // Dùng SystemClock.elapsedRealtime() thay vì currentTimeMillis() để miễn nhiễm hoàn toàn với nhảy giờ 4G/GPS!
        serviceScope.launch {
            var lastLoopElapsedMs = SystemClock.elapsedRealtime()
            var micWatchdogTicks = 0
            while (true) {
                kotlinx.coroutines.delay(1000L)
                val tickNow = System.currentTimeMillis()
                val elapsedNow = SystemClock.elapsedRealtime()
                val elapsedJumpMs = elapsedNow - lastLoopElapsedMs
                lastLoopElapsedMs = elapsedNow
                if (elapsedJumpMs >= 6_000L) {
                    mainHandler.post { handleAccWakeSequence(fromSuspendJump = true) }
                }
                micWatchdogTicks++
                if (micWatchdogTicks >= 5) {
                    micWatchdogTicks = 0
                    if (prefs.alwaysOnVoiceEnabled && !alwaysOnVoiceWatcher.isRunning()) {
                        val hasMicPerm = ContextCompat.checkSelfPermission(
                            this@ObdForegroundService,
                            Manifest.permission.RECORD_AUDIO
                        ) == PackageManager.PERMISSION_GRANTED
                        if (hasMicPerm) {
                            mainHandler.post { promoteForegroundMicIfNeeded() }
                            alwaysOnVoiceWatcher.start()
                        } else {
                            mainHandler.post {
                                overlayController.updateMicState(AlwaysOnVoiceWatcher.MicVisualState.DISCONNECTED)
                            }
                        }
                    }
                }
                if (tickNow - lastNightMoodCheckMs >= 60_000L) {
                    lastNightMoodCheckMs = tickNow
                    mainHandler.post { applyAutoNightMoodIfEnabled() }
                }
                val obdLive = _effectiveConnState.value == ConnectionState.CONNECTED || demoSimulator.isRunning
                if (!obdLive) {
                    val now = System.currentTimeMillis()
                    val hu = sensorHub.getSnapshot()
                    val gpsFresh = (now - gpsTracker.lastFixTimeMs) <= 5_000L
                    val gpsSpd = if (gpsFresh) gpsTracker.currentSpeedKmh else 0
                    val standaloneRaw = TelemetryData(
                        speedKmh = gpsSpd,
                        altitudeM = gpsTracker.currentAltitudeM,
                        slopePct = if (gpsFresh) gpsTracker.currentSlopePct else 0.0,
                        isOxproStandalone = true,
                        headingVi = gpsTracker.currentHeadingVi,
                        gpsAccuracyM = gpsTracker.currentAccuracyM,
                        gForce = hu.currentGForce,
                        peakBrakeG = hu.peakBrakeG,
                        peakCornerG = hu.peakCornerG,
                        headUnitTempC = hu.headUnitTempC,
                        freeRamPct = hu.freeRamPct,
                        wifiLevel = hu.wifiLevel,
                        isOnline = hu.isOnline,
                        hardBrakeEventMs = hu.hardBrakeEventMs,
                        sharpCornerEventMs = hu.sharpCornerEventMs,
                        roughRoadEventMs = hu.roughRoadEventMs,
                        lastUpdatedMs = now
                    )
                    processTelemetry(standaloneRaw, preFetchedHu = hu)
                }
            }
        }

        serviceScope.launch {
            elmManager.connectionState.collect { state ->
                if (!demoSimulator.isRunning) {
                    _effectiveConnState.value = state
                    if (state == ConnectionState.DISCONNECTED || state == ConnectionState.RECONNECTING) {
                        ttsEngine.resetStates()
                    }
                    overlayController.update(state, _telemetry.value)
                    updateNotificationNow(state, _telemetry.value)
                }
            }
        }
    }

    private fun processTelemetry(
        rawTelemetry: TelemetryData,
        preFetchedHu: HeadUnitSensorHub.Snapshot? = null
    ) {
        val gpsAlt = if (prefs.altitudeSlopeEnabled) gpsTracker.currentAltitudeM else null
        val gpsSlope = if (prefs.altitudeSlopeEnabled) gpsTracker.currentSlopePct else null
        val huSnap = if (rawTelemetry.isOxproStandalone) null else (preFetchedHu ?: sensorHub.getSnapshot())
        val canbusSteer = FytSyuCanbusBridge.getFreshSteeringAngleDeg() ?: reverseDetector.getFreshSteeringAngleDeg()
        val liveSnap = preFetchedHu ?: huSnap ?: sensorHub.getSnapshot()
        val spdNow = rawTelemetry.speedKmh ?: 0
        val resolvedSteerDeg: Int? = when {
            canbusSteer != null -> canbusSteer
            spdNow >= 3 && liveSnap.steeringImuSource.isNotBlank() -> liveSnap.estimatedSteeringDeg
            else -> null
        }
        val resolvedSteerSrc: String = when {
            canbusSteer != null -> "Canbus"
            resolvedSteerDeg != null -> liveSnap.steeringImuSource
            else -> ""
        }
        val canbusDoorOpen = FytSyuCanbusBridge.anyDoorOpen
            ?: if (OxproAccessibilityService.isCanbusDoorPopupActive()) true else null
        val resolvedDoorAjar = canbusDoorOpen ?: rawTelemetry.doorAjar
        val resolvedDoorSummary = FytSyuCanbusBridge.buildOpenDoorsSummary()
        val mergedRaw = if (huSnap != null) {
            rawTelemetry.copy(
                headingVi = gpsTracker.currentHeadingVi,
                gpsAccuracyM = gpsTracker.currentAccuracyM,
                gForce = huSnap.currentGForce,
                peakBrakeG = huSnap.peakBrakeG,
                peakCornerG = huSnap.peakCornerG,
                headUnitTempC = huSnap.headUnitTempC,
                freeRamPct = huSnap.freeRamPct,
                wifiLevel = huSnap.wifiLevel,
                isOnline = huSnap.isOnline,
                hardBrakeEventMs = huSnap.hardBrakeEventMs,
                sharpCornerEventMs = huSnap.sharpCornerEventMs,
                roughRoadEventMs = huSnap.roughRoadEventMs,
                doorAjar = resolvedDoorAjar,
                openDoorsSummary = resolvedDoorSummary,
                steeringAngleDeg = resolvedSteerDeg,
                steeringSource = resolvedSteerSrc
            )
        } else {
            rawTelemetry.copy(
                doorAjar = resolvedDoorAjar,
                openDoorsSummary = resolvedDoorSummary,
                steeringAngleDeg = resolvedSteerDeg,
                steeringSource = resolvedSteerSrc
            )
        }
        val (withTrend, trip) = tripTracker.onSample(
            raw = mergedRaw,
            fuelPriceVndPerLiter = prefs.fuelPriceVndPerLiter,
            gpsAltitudeM = gpsAlt,
            gpsSlopePct = gpsSlope,
            activeDtcCount = lastKnownDtcCount,
            fuelVeMultiplier = prefs.fuelVeMultiplier
        )
        val (alertLevel, alertText) = ttsEngine.evaluateAndAlert(withTrend)
        if (alertLevel != AlertLevel.NORMAL && alertText.isNotBlank()) {
            val lvlTag = if (alertLevel == AlertLevel.DANGER) "🚨 [Nguy hiểm]" else "⚠️ [Cảnh báo]"
            tripTracker.recordAlertEvent("$lvlTag $alertText")
        }
        val enriched = withTrend.copy(alertLevel = alertLevel, activeAlertText = alertText)
        _telemetry.value = enriched
        _tripStats.value = trip.copy(alertLog = tripTracker.getAlertHistory())
        sensorHub.updateVehicleSpeed(enriched.speedKmh)
        if (::alwaysOnVoiceWatcher.isInitialized) {
            alwaysOnVoiceWatcher.updateVehicleSpeed(enriched.speedKmh)
        }
        val isPoorVisibilityWeather = OnlineQuickLookupEngine.getPoorVisibilityWeatherLabel() != null
        if (!ttsEngine.isSpeakingNow && !ttsEngine.isMusicDuckedNow) {
            val nowMsTick = System.currentTimeMillis()
            val roughRoadRecent = enriched.roughRoadEventMs > 0L && (nowMsTick - enriched.roughRoadEventMs) <= 10_000L
            val activeWarn = enriched.alertLevel != AlertLevel.NORMAL || enriched.isLongDownhillD
            speedAutoVol.onContextSample(
                speedKmh = enriched.speedKmh,
                isReversing = ::reverseDetector.isInitialized && reverseDetector.isInReverse,
                doorAjar = enriched.doorAjar == true,
                isHeavyClimb = enriched.isHeavyClimb,
                isRainingOrFog = isPoorVisibilityWeather,
                idlingSec = enriched.idlingDurationSec,
                isRoughRoad = roughRoadRecent,
                hasActiveWarning = activeWarn
            )
        }
        maybeAutoPlayContextMusic(enriched, isPoorVisibilityWeather)
        ambientCompanion.onTelemetryTick(enriched, trip)
        csvLogger.appendSample(enriched, prefs.csvLoggingEnabled && !demoSimulator.isRunning)
        if (!demoSimulator.isRunning && trip.distanceKm - lastPersistedTripKm >= 0.5) {
            val delta = (trip.distanceKm - lastPersistedTripKm).toFloat()
            lastPersistedTripKm = trip.distanceKm
            prefs.totalOdoKm = prefs.totalOdoKm + delta
        }
        // Tự kết thúc & lưu chuyến đi (>= 1.0 km) khi xe dừng hẳn >= 180s (3 phút, tránh kích hoạt nhầm khi dừng đèn đỏ 20-90s)
        if (!demoSimulator.isRunning && !tripSavedThisRun && trip.distanceKm >= 1.0 && enriched.idlingDurationSec >= 180L) {
            finalizeAndShowGoodbyeCard(trip)
        }
        val curState = _effectiveConnState.value
        mainHandler.post {
            overlayController.update(curState, enriched)
            edgeLedController.update(enriched)
            updateNotificationThrottled(curState, enriched)
        }
    }

    /**
     * Tự động mở nhạc nền ẩn (Zing Cách 7) phù hợp theo hoàn cảnh xe:
     * - Chỉ chạy khi người dùng bật tùy chọn trong Cài đặt, xe đã chạy ổn định (>=15s sau khởi động/ACC),
     *   không có nhạc/YouTube/cuộc gọi/TTS đang phát, không đang bật chế độ yên tĩnh, và không đang lùi xe.
     * - Tôn trọng thao tác tạm dừng thủ công (FrozenZingHiddenPlayer.hasActiveSession()).
     */
    private fun maybeAutoPlayContextMusic(data: TelemetryData, isPoorVisibilityWeather: Boolean) {
        if (!prefs.contextAutoMusicEnabled) return
        if (contextMusicLaunching || demoSimulator.isRunning) return
        if (ttsEngine.isSpeakingNow || ttsEngine.isMusicDuckedNow) return
        if (prefs.quietUntilMs > System.currentTimeMillis()) return
        if (::reverseDetector.isInitialized && reverseDetector.isInReverse) return

        val nowElapsed = SystemClock.elapsedRealtime()
        if (nowElapsed - contextMusicWakeElapsedMs < 10_000L) return

        val speed = data.speedKmh ?: 0

        // Kiểm tra xem hiện tại có phải là phiên nhạc DO CHÍNH HỆ THỐNG TỰ BẬT đang chạy không:
        // - Nếu chủ xe tự yêu cầu mở nhạc (hoặc chủ xe bấm tạm dừng tay) -> TUYỆT ĐỐI KHÔNG tự tắt hay đổi bài!
        // - Nếu là nhạc do hệ thống tự bật -> được phép tự dừng bài cũ và đổi sang bài mới khi hoàn cảnh / tâm trạng thay đổi!
        val isOwnAutoPlaying = FrozenZingHiddenPlayer.isAutoContextSession && FrozenZingHiddenPlayer.isActiveOrPlaying()
        if (!isOwnAutoPlaying && (FrozenZingHiddenPlayer.isActiveOrPlaying() || FrozenZingHiddenPlayer.hasActiveSession())) return

        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (am != null) {
            val mode = runCatching { am.mode }.getOrDefault(AudioManager.MODE_NORMAL)
            if (mode == AudioManager.MODE_IN_CALL ||
                mode == AudioManager.MODE_IN_COMMUNICATION ||
                mode == AudioManager.MODE_RINGTONE
            ) return
        }
        // Nếu không phải phiên tự động của chính mình -> chặn nếu có ứng dụng nhạc/YouTube/Radio ngoài đang phát
        if (!isOwnAutoPlaying) {
            val sessionMusic = OxproNotificationListenerService.isAnyMediaPlayingNow(this)
            val directDigitalMusic = EdgeLedOverlayController.isDirectDigitalAudioActive(1_200L)
            val mcuMediaActive = FytSyuCanbusBridge.isMcuMediaSourceActive()
            if (sessionMusic || directDigitalMusic || mcuMediaActive) return
        }

        val cal = Calendar.getInstance()
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val dow = cal.get(Calendar.DAY_OF_WEEK)
        val isWeekend = dow == Calendar.SATURDAY || dow == Calendar.SUNDAY
        val slopeAbs = kotlin.math.abs(data.slopePct ?: 0.0)
        val isTrafficJam = speed in 1..18 && data.idlingDurationSec >= 30L
        val cabinMood = if (::ambientCompanion.isInitialized) ambientCompanion.getRecentCabinMoodTag() else null
        val (contextTag, queryPool) = when {
            cabinMood == "BABY_CALM" -> "BABY_CALM" to listOf(
                "nhạc thiếu nhi vui nhộn nhẹ nhàng cho bé",
                "nhạc ru ngủ êm dịu không lời cho bé"
            )
            cabinMood == "WAKE_UP" -> "WAKE_UP" to listOf(
                "nhạc remix sôi động tỉnh táo lái xe",
                "nhạc trẻ sôi động năng lượng lái xe đường dài"
            )
            cabinMood == "SLEEP_SOFT" -> "SLEEP_SOFT" to listOf(
                "nhạc piano không lời cực nhẹ nhàng êm ái",
                "nhạc không lời thư giãn dịu nhẹ ngủ ngon"
            )
            isPoorVisibilityWeather -> "RAIN" to listOf(
                "nhạc acoustic mưa chill nhẹ nhàng lái xe",
                "nhạc lofi trời mưa thư giãn lái xe",
                "nhạc ballad ngày mưa nhẹ nhàng dễ chịu"
            )
            hour >= 21 || hour < 5 -> "NIGHT" to listOf(
                "nhạc không lời piano chill lái xe ban đêm",
                "nhạc trữ tình sâu lắng lái xe đêm",
                "nhạc jazz lofi êm dịu lái xe khuya"
            )
            data.isHeavyClimb || slopeAbs >= 5.0 -> "MOUNTAIN" to listOf(
                "nhạc không lời tập trung lái xe đường đèo",
                "nhạc guitar acoustic nhẹ nhàng đi đường đèo",
                "nhạc không lời du dương lái xe miền núi"
            )
            speed >= 65 -> "HIGHWAY" to listOf(
                "nhạc remix sôi động lái xe đường dài",
                "nhạc trẻ sôi động tỉnh táo lái xe cao tốc",
                "nhạc Việt chill remix lái xe đường trường"
            )
            isTrafficJam -> "TRAFFIC" to listOf(
                "nhạc acoustic nhẹ nhàng thư giãn lúc kẹt xe",
                "nhạc lofi chill giảm căng thẳng lái xe phố",
                "nhạc piano nhẹ nhàng bình tĩnh lái xe"
            )
            hour in 17..18 -> "SUNSET" to listOf(
                "nhạc ballad chiều hoàng hôn tan tầm",
                "nhạc acoustic chiều muộn nhẹ nhàng lái xe",
                "nhạc indie Việt chill buổi chiều"
            )
            hour in 5..10 -> "MORNING" to listOf(
                "nhạc trẻ vui tươi năng lượng buổi sáng",
                "nhạc acoustic cà phê sáng dễ chịu",
                "nhạc V-Pop nhẹ nhàng khởi đầu ngày mới"
            )
            isWeekend -> "WEEKEND" to listOf(
                "nhạc du lịch chill cuối tuần vui tươi",
                "nhạc indie Việt phóng khoáng đi chơi xa",
                "nhạc trẻ nhẹ nhàng dạo phố cuối tuần"
            )
            else -> "CITY" to listOf(
                "nhạc Việt chill nhẹ nhàng lái xe",
                "nhạc trẻ ballad dễ nghe đi phố",
                "nhạc acoustic Việt thư giãn trên xe"
            )
        }
        val daySeed = cal.get(Calendar.DAY_OF_YEAR)
        val query = queryPool[(daySeed + contextMusicVariantCursor++) % queryPool.size]

        if (isOwnAutoPlaying) {
            // Đang phát nhạc tự động: chỉ đổi sang bài mới khi hoàn cảnh/tâm trạng thực sự thay đổi
            if (contextTag == lastContextMusicTag) return
            val isUrgentMoodOrScene = contextTag in setOf("BABY_CALM", "WAKE_UP", "SLEEP_SOFT", "RAIN", "HIGHWAY", "MOUNTAIN")
            val minSwitchGapMs = if (isUrgentMoodOrScene) 2 * 60_000L else 8 * 60_000L
            if (nowElapsed - lastContextMusicAttemptMs < minSwitchGapMs) return
        } else {
            if (lastContextMusicAttemptMs > 0L && nowElapsed - lastContextMusicAttemptMs < 90_000L) return
            if (contextMusicStartedThisTrip) {
                val changedContext = contextTag != lastContextMusicTag
                if (!changedContext || nowElapsed - lastContextMusicAttemptMs < 15 * 60_000L) return
            }
        }

        if (!OnlineQuickLookupEngine.isOnline(this)) {
            lastContextMusicAttemptMs = nowElapsed
            return
        }

        contextMusicLaunching = true
        lastContextMusicAttemptMs = nowElapsed
        lastContextMusicTag = contextTag
        contextMusicStartedThisTrip = true

        serviceScope.launch(Dispatchers.IO) {
            try {
                LocalVoiceCommandRouter.playMusicLikeKiki(
                    context = applicationContext,
                    query = query,
                    preferZing = true,
                    strictZingOnly = true,
                    isAutoContext = true
                )
            } catch (_: Throwable) {
            } finally {
                contextMusicLaunching = false
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                if (!demoSimulator.isRunning && _tripStats.value.distanceKm >= 1.0 && !tripSavedThisRun) {
                    finalizeAndShowGoodbyeCard(_tripStats.value)
                }
                demoSimulator.stop()
                overlayController.hide()
                edgeLedController.hide()
                stopMusicAecCapture()
                elmManager.stop()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_OVERLAY -> {
                if (overlayController.isShowing) overlayController.hide() else overlayController.show()
            }
            ACTION_SHOW_OVERLAY -> overlayController.show()
            ACTION_SNOOZE_OVERLAY -> {
                overlayController.hide()
                mainHandler.postDelayed({ overlayController.show() }, 30_000L)
            }
            ACTION_APPLY_MOOD -> {
                overlayController.refreshPreferences()
                edgeLedController.refreshPreferences()
                edgeLedController.triggerWelcomeSweep()
            }
            ACTION_REFRESH_OVERLAY -> {
                overlayController.refreshPreferences()
            }
            ACTION_PREVIEW_VISUALS -> {
                overlayController.refreshPreferences()
                edgeLedController.refreshPreferences()
                ttsEngine.applyVoiceSettings()
            }
            ACTION_TOGGLE_DEMO -> {
                toggleDemoMode()
            }
            ACTION_REFRESH_PREFS -> {
                overlayController.refreshPreferences()
                edgeLedController.refreshPreferences()
                ttsEngine.applyVoiceSettings()
                gpsTracker.start()
                applyAutoNightMoodIfEnabled()
                if (::geminiLiveEngine.isInitialized) {
                    if (prefs.geminiLiveEnabled || prefs.alwaysUseGemini4Live) {
                        geminiLiveEngine.reconnectIfConfigChanged()
                        geminiLiveEngine.startIfEnabled()
                    } else {
                        geminiLiveEngine.stop()
                    }
                }
                if (prefs.alwaysOnVoiceEnabled && !prefs.steeringWheelPttOnlyEnabled) {
                    ambientCompanion.stop()
                    promoteForegroundMicIfNeeded()
                    VoiceModelDownloader.ensureModelsAsync(this, serviceScope) {
                        alwaysOnVoiceWatcher.reloadOnnxModels()
                    }
                    alwaysOnVoiceWatcher.start()
                } else {
                    FadilMelodyHumEngine.stop()
        alwaysOnVoiceWatcher.stop()
                    if (prefs.companionModeEnabled && prefs.ambientMicWatchEnabled) ambientCompanion.start() else ambientCompanion.stop()
                }
            }
            ACTION_RECONNECT -> {
                if (!demoSimulator.isRunning) elmManager.reconnectNow()
            }
            ACTION_RELOAD_VOICE_MODELS -> {
                if (::alwaysOnVoiceWatcher.isInitialized) {
                    alwaysOnVoiceWatcher.reloadOnnxModels()
                }
            }
            ACTION_START_MUSIC_AEC_CAPTURE -> {
                val resCode = intent.getIntExtra(EXTRA_PROJECTION_RESULT_CODE, Activity.RESULT_CANCELED)
                @Suppress("DEPRECATION")
                val dataIntent: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_PROJECTION_DATA, Intent::class.java)
                } else {
                    intent.getParcelableExtra(EXTRA_PROJECTION_DATA)
                }
                startMusicAecCapture(resCode, dataIntent)
            }
            ACTION_STOP_MUSIC_AEC_CAPTURE -> {
                stopMusicAecCapture()
            }
            ACTION_TEST_TTS -> {
                if (::geminiLiveEngine.isInitialized) {
                    geminiLiveEngine.stopSpeaking()
                }
                ttsEngine.stopSpeaking()
                if ((prefs.alwaysUseGemini4Live || prefs.geminiLiveEnabled) && prefs.ttsPreferOnlineVoice && ::geminiLiveEngine.isInitialized) {
                    if (!prefs.geminiLiveEnabled) prefs.geminiLiveEnabled = true
                    geminiLiveEngine.reconnectIfConfigChanged()
                    geminiLiveEngine.startIfEnabled()
                }
                ttsEngine.applyVoiceSettings()
                val name = prefs.resolveActiveOwnerName(this)
                ttsEngine.speak("$name ơi, em đang thử giọng đây nè. Nhiệt độ nước làm mát đang êm ru ở 89 độ C, điện áp 14 phẩy 1 vôn, nghe giọng em có mềm và êm tai hơn chưa ạ?", force = true, bypassDedupe = true)
            }
            ACTION_ACC_WAKE -> {
                handleAccWakeSequence()
            }
            ACTION_TEST_GREETING -> {
                if (::geminiLiveEngine.isInitialized) {
                    geminiLiveEngine.stopSpeaking()
                }
                ttsEngine.stopSpeaking()
                if ((prefs.alwaysUseGemini4Live || prefs.geminiLiveEnabled) && prefs.ttsPreferOnlineVoice && ::geminiLiveEngine.isInitialized) {
                    if (!prefs.geminiLiveEnabled) prefs.geminiLiveEnabled = true
                    geminiLiveEngine.reconnectIfConfigChanged()
                    geminiLiveEngine.startIfEnabled()
                }
                ttsEngine.applyVoiceSettings()
                ttsEngine.speak(ttsEngine.buildGreetingMessage(_telemetry.value), force = true, bypassDedupe = true)
            }
            ACTION_PAUSE_AMBIENT_MIC -> {
                ambientCompanion.setPausedForVoice(true)
            }
            ACTION_RESUME_AMBIENT_MIC -> {
                ambientCompanion.setPausedForVoice(prefs.alwaysOnVoiceEnabled)
            }
            ACTION_PUSH_TO_TALK -> {
                handlePushToTalkTrigger()
            }
            ACTION_VOICE_LISTEN -> {
                smoothMusicDuckController.onForcePushToTalkDuck()
                if (ttsEngine.isSpeakingNow) {
                    ttsEngine.stopSpeakingByBargeIn()
                    headlessVoice.onExternalBargeIn()
                } else {
                    ttsEngine.stopSpeaking()
                }
                if (!alwaysOnVoiceWatcher.triggerPushToTalkCapture()) {
                    headlessVoice.toggleListen()
                }
            }
            ACTION_PAUSE_VOICE_WATCH -> {
                alwaysOnVoiceWatcher.setPausedForEnrollment(true)
            }
            ACTION_RESUME_VOICE_WATCH -> {
                alwaysOnVoiceWatcher.setPausedForEnrollment(false)
                if (prefs.alwaysOnVoiceEnabled) alwaysOnVoiceWatcher.start()
            }
            ACTION_SPEAK_TEXT -> {
                val msg = intent?.getStringExtra(EXTRA_SPEAK_TEXT).orEmpty()
                val queueAdd = intent?.getBooleanExtra(EXTRA_SPEAK_QUEUE, false) == true
                if (msg.isNotBlank()) ttsEngine.speak(msg, force = true, queueAdd = queueAdd)
            }
            else -> {
                if (prefs.autoConnectOnLaunch && !demoSimulator.isRunning) {
                    elmManager.start()
                }
                overlayController.show()
                overlayController.updateMicState(alwaysOnVoiceWatcher.currentMicState)
                edgeLedController.show()
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    private fun applyAutoNightMoodIfEnabled() {
        if (!prefs.autoNightMoodEnabled) return
        val now = System.currentTimeMillis()
        val gpsFresh = (now - gpsTracker.lastFixTimeMs) <= 5_000L
        val absSlope = kotlin.math.abs(gpsTracker.currentSlopePct ?: 0.0)
        if (gpsFresh && absSlope >= 4.0) {
            lastSteepSlopeMs = now
        }
        val inMountainPass = lastSteepSlopeMs > 0L &&
            ((gpsFresh && absSlope >= 2.5) || (now - lastSteepSlopeMs) < 120_000L)
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val isNight = hour >= 18 || hour < 6
        val targetMood = when {
            inMountainPass -> DriveMood.MOUNTAIN
            isNight -> DriveMood.NIGHT_CALM
            else -> DriveMood.CHILL
        }
        if (prefs.driveMood != targetMood) {
            prefs.applyDriveMood(targetMood)
            edgeLedController.refreshPreferences()
            overlayController.refreshPreferences()
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            com.fadil.obdhud.diagnostics.RuntimeHealthMonitor.recordEvent("LOW_RAM", "Hệ thống báo thiếu RAM (level=$level), tự xả bộ nhớ đệm", autoHealed = true)
            runCatching { System.gc() }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        runCatching {
            startForegroundSafe(buildNotification("${_effectiveConnState.value.labelVi} | HUD & Mic đang chạy nền"))
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        FadilMelodyHumEngine.onHummingStateChanged = null
        FadilMelodyHumEngine.onVisualizerPcm = null
        FadilMelodyHumEngine.stop()
        SpeakerVoiceprintEngine.stopPreviewPlayback()
        speedAutoVol.restoreBaseline()
        stopMusicAecCapture()
        if (::geminiLiveEngine.isInitialized) geminiLiveEngine.release()
        alwaysOnVoiceWatcher.stop()
        headlessVoice.shutdown()
        ambientCompanion.stop()
        reverseDetector.stop()
        FytSyuCanbusBridge.disconnect()
        sensorHub.stop()
        if (powerReceiverRegistered) {
            runCatching { unregisterReceiver(powerSleepReceiver) }
            powerReceiverRegistered = false
        }
        gpsTracker.stop()
        demoSimulator.stop()
        overlayController.hide()
        edgeLedController.hide()
        elmManager.stop()
        if (::smoothMusicDuckController.isInitialized) smoothMusicDuckController.restoreImmediately()
        ttsEngine.shutdown()
        serviceScope.cancel()
        isRunning = false
        if (activeInstance === this) activeInstance = null
        super.onDestroy()
    }

    fun isOverlayShowing(): Boolean = overlayController.isShowing

    fun refreshOverlayWindowLayerNow() {
        mainHandler.post {
            if (::overlayController.isInitialized && overlayController.isShowing) {
                overlayController.reattachIfWindowLayerChanged()
            }
        }
    }

    fun bringOverlayToFrontForVietmap() {
        mainHandler.post {
            if (::overlayController.isInitialized && overlayController.isShowing && prefs.overlayOnTopOfVietmapEnabled) {
                overlayController.bringToFront()
            }
        }
    }

    fun setOverlayVisible(visible: Boolean): Boolean {
        return if (visible) overlayController.show() else {
            overlayController.hide()
            false
        }
    }

    fun isDemoRunning(): Boolean = demoSimulator.isRunning

    fun toggleDemoMode(): Boolean {
        return if (demoSimulator.isRunning) {
            demoSimulator.stop()
            ttsEngine.resetStates()
            _effectiveConnState.value = elmManager.connectionState.value
            overlayController.update(_effectiveConnState.value, TelemetryData())
            false
        } else {
            elmManager.stop()
            tripTracker.reset()
        sensorHub.resetTripPeaks()
        ambientCompanion.resetTrip()
            ttsEngine.resetStates()
            _effectiveConnState.value = ConnectionState.DEMO
            demoSimulator.start()
            overlayController.show()
            true
        }
    }


    fun getCsvLogsInfo(): String {
        val files = csvLogger.listRecentLogs()
        return if (files.isEmpty()) {
            "Chưa có file nhật ký CSV nào."
        } else {
            "Đã lưu ${files.size}/10 chuyến gần nhất:\n" + files.take(5).joinToString("\n") {
                "• ${it.name} (${it.length() / 1024} KB)"
            }
        }
    }

    fun setScanPaused(paused: Boolean) {
        elmManager?.setScanPaused(paused)
    }

    suspend fun probeActiveEcuModules(onProgress: ((String) -> Unit)? = null): List<Pair<EcuModuleProbe, Boolean>> {
        val mgr = elmManager ?: return emptyList()
        val modules = HiddenPidScanner.GM_ECU_MODULES
        return modules.mapIndexed { idx, mod ->
            onProgress?.invoke("⏳ Bước 1/3: Dò hộp ECU ${idx + 1}/${modules.size} (${mod.header} - ${mod.label})...")
            val raw = runCatching {
                mgr.executeExclusiveCommand(mod.probeCmd, header = mod.header, timeoutMs = 900L)
            }.getOrDefault("")
            val upper = raw.uppercase(Locale.ROOT).replace(" ", "")
            // Phản hồi dương của TesterPresent (3E00 -> 7E00) hoặc bất kỳ phản hồi UDS 7F nào đều chứng tỏ hộp ECU có mặt trên HS-CAN
            val alive = upper.isNotBlank() &&
                !PidParser.isErrorResponse(raw) &&
                (upper.contains("7E") || upper.contains("7F") || upper.contains("50"))
            mod to alive
        }
    }

    suspend fun scanSupportedMode01Pids(onProgress: ((String) -> Unit)? = null): List<Pair<Int, String>> {
        val mgr = elmManager ?: return emptyList()
        val blocks = listOf("0100" to 0x01, "0120" to 0x21, "0140" to 0x41, "0160" to 0x61)
        val found = mutableListOf<Int>()
        for ((idx, pair) in blocks.withIndex()) {
            val (cmd, base) = pair
            onProgress?.invoke("⏳ Bước 2/3: Giải mã bảng SAE Mode 01 (${idx + 1}/${blocks.size}: $cmd)...")
            val raw = runCatching { mgr.executeExclusiveCommand(cmd, header = "", timeoutMs = 1200L) }.getOrDefault("")
            val pids = HiddenPidScanner.decodeMode01Bitmask(raw, base)
            if (pids.isEmpty() && base > 0x01) break
            found.addAll(pids)
        }
        return found.distinct().sorted().map { pid ->
            pid to (HiddenPidScanner.SAE_MODE01_NAMES[pid] ?: String.format(Locale.US, "PID 01%02X", pid))
        }
    }

    suspend fun scanHiddenPids(
        aliveEcuHeaders: Set<String>? = null,
        onProgress: ((String) -> Unit)? = null
    ): List<PidScanResult> {
        val secondaryOnlyHeaders = setOf("241", "242", "243", "244", "245", "246", "247", "248", "24A", "7E1")
        val filtered = HiddenPidScanner.candidatesForCar(prefs.selectedCarId).filter { cand ->
            val hdr = cand.config.header.trim().uppercase(Locale.ROOT)
            !(aliveEcuHeaders != null && hdr in secondaryOnlyHeaders && hdr !in aliveEcuHeaders)
        }
        var okCount = 0
        return filtered.mapIndexed { idx, cand ->
            onProgress?.invoke("⏳ Bước 3/3: Quét PID ${idx + 1}/${filtered.size} (${cand.config.command}) • Đã thấy $okCount mã...")
            val (raw, parsed) = testCustomPid(cand.config)
            val ok = parsed != null && !PidParser.isErrorResponse(raw)
            if (ok) okCount++
            PidScanResult(cand, raw, parsed, ok)
        }
    }

    fun finalizeAndShowGoodbyeCard(stats: TripStats = _tripStats.value, minDistanceKm: Double = 1.0) {
        if (stats.distanceKm < minDistanceKm || tripSavedThisRun) return
        tripSavedThisRun = true
        val lat = gpsTracker.lastLat
        val lon = gpsTracker.lastLon
        if (lat != null && lon != null) {
            prefs.lastParkedLat = lat
            prefs.lastParkedLon = lon
            prefs.lastParkedTimeMs = System.currentTimeMillis()
        }
        companionMemory.recordCompletedTrip(stats)
        val record = tripHistoryRepo.saveTrip(stats)
        if (prefs.tripGoodbyeCardEnabled) {
            val costStr = String.format(Locale.US, "%,d", record.fuelCostVnd).replace(',', '.')
            val kmStr = String.format(Locale.US, "%.1f", record.distanceKm)
            val lStr = String.format(Locale.US, "%.2f", record.fuelLiters)
            val ectStr = record.peakEctC?.let { "${it}°C" } ?: "--"
            val summary = "${kmStr} km  •  ${lStr}L (${costStr}đ)\nĐỉnh nước: $ectStr  •  Eco: ${record.ecoScore}"
            mainHandler.post { overlayController.showTripGoodbyeCard(summary, 8000L) }
        }
    }

    fun getMonthlyTripReport(): String = tripHistoryRepo.formatReportText()

    fun buildOxproSensorReport(): String {
        val data = _telemetry.value
        val hasGpsPerm = gpsTracker.hasLocationPermission()
        val hasGpsFix = gpsTracker.lastFixTimeMs > 0L
        val hasImu = sensorHub.hasImuHardware
        val hasCpu = data.headUnitTempC != null
        val hasRam = data.freeRamPct != null
        return buildString {
            appendLine(if (hasGpsPerm && hasGpsFix) "✓ GPS OXPRO: Đang thu sóng (Tốc ${data.speedKmh ?: 0} km/h, ±${data.gpsAccuracyM ?: 0}m, Cao ${data.altitudeM ?: 0}m)" else if (hasGpsPerm) "⚠ GPS OXPRO: Đã cấp quyền, đang chờ bắt vệ tinh ngoài trời" else "✗ GPS OXPRO: Chưa cấp quyền Vị trí")
            appendLine(if (hasImu) String.format(Locale.US, "✓ Cảm biến Gia tốc (IMU): Có phần cứng (Hiện tại %.2fg)", data.gForce) else "✗ Cảm biến Gia tốc (IMU): Mạch màn hình không có chip IMU")
            appendLine(if (hasCpu) "✓ Nhiệt độ CPU/SoC: Đọc được (${data.headUnitTempC}°C)" else "✗ Nhiệt độ CPU/SoC: ROM chặn đọc thermal_zone")
            appendLine(if (hasRam) "✓ Bộ nhớ RAM: Còn trống ${data.freeRamPct}%" else "✗ Bộ nhớ RAM: Không đọc được")
            appendLine(if (data.isOnline) "✓ Mạng / Wi-Fi: Đang kết nối (${data.wifiLevel.coerceIn(0, 4)}/4 vạch)" else "○ Mạng / Wi-Fi: Đang chạy 100% Offline")
            appendLine("✓ Micro không gian cabin: ${ambientCompanion.getCabinNoiseLevelVi()}")
            appendLine("✓ Canbus số lùi (Cam 360): Đang lắng nghe (${if (reverseDetector.isInReverse) "Đang số R" else "Bình thường"})")
            appendLine(FytSyuCanbusBridge.getShortStatusLine())
        }.trim()
    }

    fun clearTripHistory() {
        tripHistoryRepo.clearAll()
    }

    fun getAlertHistory(): List<String> = tripTracker.getAlertHistory()

    fun clearAlertHistory() {
        tripTracker.clearAlertHistory()
        _tripStats.value = _tripStats.value.copy(alertLog = emptyList())
    }

    fun resetTrip() {
        if (!demoSimulator.isRunning && _tripStats.value.distanceKm >= 1.0 && !tripSavedThisRun) {
            finalizeAndShowGoodbyeCard(_tripStats.value)
        }
        tripTracker.reset()
        lastPersistedTripKm = 0.0
        tripSavedThisRun = false
        _tripStats.value = TripStats()
    }

    fun startConnection() {
        demoSimulator.stop()
        elmManager.start()
    }

    fun stopConnection() {
        demoSimulator.stop()
        elmManager.stop()
    }

    suspend fun scanDtcCodes(): DtcScanResult {
        if (demoSimulator.isRunning) {
            val sample = listOf(dtcRepo.lookup("P0217", false), dtcRepo.lookup("P0562", true))
            return DtcScanResult(
                storedCodes = listOf(sample[0]),
                pendingCodes = listOf(sample[1]),
                rawResponse = "DEMO"
            )
        }
        return try {
            val raw03 = elmManager.executeExclusiveCommand("03", timeoutMs = 4000L)
            val raw07 = elmManager.executeExclusiveCommand("07", timeoutMs = 4000L)
            val stored = DtcParser.parseDtcCodes(raw03, "43").map { dtcRepo.lookup(it, isPending = false) }
            val pending = DtcParser.parseDtcCodes(raw07, "47").map { dtcRepo.lookup(it, isPending = true) }
            lastKnownDtcCount = stored.size + pending.size
            DtcScanResult(storedCodes = stored, pendingCodes = pending, rawResponse = "Mode 03: $raw03\nMode 07: $raw07")
        } catch (e: Exception) {
            DtcScanResult(errorMessage = e.message ?: "Không đọc được mã lỗi")
        }
    }

    suspend fun clearDtcCodes(): Result<String> {
        if (demoSimulator.isRunning) return Result.success("Đã xóa mã lỗi mẫu trong chế độ Mô phỏng.")
        return runCatching {
            val raw = elmManager.executeExclusiveCommand("04", timeoutMs = 4000L)
            if (raw.uppercase().contains("44") || !PidParser.isErrorResponse(raw)) {
                lastKnownDtcCount = 0
                "Đã gửi lệnh xóa mã lỗi (Mode 04). Phản hồi: $raw"
            } else {
                throw RuntimeException("ECU từ chối xóa lỗi: $raw")
            }
        }
    }

    suspend fun testCustomPid(cfg: CustomPidConfig): Pair<String, Double?> {
        return try {
            val raw = elmManager.executeExclusiveCommand(cfg.command, cfg.header, 3000L)
            val parsed = PidParser.parseCustomPid(raw, cfg.command, cfg.formula)
            raw to parsed
        } catch (e: Exception) {
            "Lỗi: ${e.message}" to null
        }
    }

    @Volatile
    private var lastPttTriggerMs: Long = 0L

    private fun handlePushToTalkTrigger() {
        val now = System.currentTimeMillis()
        // Chống kích đúp toàn cục từ phần cứng/Accessibility trong 500ms
        if (now - lastPttTriggerMs < 500L) return
        lastPttTriggerMs = now
        // Ấn nút mic lần 2 khi đang nghe -> hủy ép nghe ngay (không gửi lệnh, ẩn khung đang nghe)
        if (::headlessVoice.isInitialized && headlessVoice.isListeningNow()) {
            headlessVoice.cancelListening()
            return
        }

        smoothMusicDuckController.onForcePushToTalkDuck()
        if (ttsEngine.isSpeakingNow) {
            ttsEngine.stopSpeakingByBargeIn()
            headlessVoice.onExternalBargeIn()
        } else {
            ttsEngine.stopSpeaking()
        }
        showingPassiveListenCard = false
        val owner = prefs.resolveActiveOwnerName(this)
        overlayController.showVoiceCard("🎤 Đang nghe $owner (Vô-lăng)...", "Nhạc đã hạ êm — $owner nói lệnh ngay đi ạ!", true, 8_000L)
        if (!alwaysOnVoiceWatcher.triggerPushToTalkCapture()) {
            headlessVoice.restartListen()
        }
    }

    private fun startMusicAecCapture(resultCode: Int, data: Intent?) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (resultCode != Activity.RESULT_OK || data == null) return
        stopMusicAecCapture()
        // Android 14 (API 34) bắt buộc gọi startForeground(..., FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION) TRƯỚC getMediaProjection()
        hasActiveMediaProjection = true
        startForegroundSafe(buildNotification("${_effectiveConnState.value.labelVi} | Khử nhạc 2 kênh (AEC)"))
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        val projection = runCatching { mgr?.getMediaProjection(resultCode, data) }.getOrNull()
        if (projection == null) {
            stopMusicAecCapture()
            return
        }
        val capturer = SystemAudioRefCapturer(projection) {
            mainHandler.post { stopMusicAecCapture() }
        }
        if (capturer.start()) {
            audioRefCapturer = capturer
            isMusicAecCaptureActive = true
            if (::alwaysOnVoiceWatcher.isInitialized) {
                alwaysOnVoiceWatcher.attachAudioRefCapturer(capturer)
                liveAecTelemetryProvider = { alwaysOnVoiceWatcher.getMusicAecTelemetry() }
            }
        } else {
            capturer.stop(notifyExternal = false)
            stopMusicAecCapture()
        }
    }

    private fun stopMusicAecCapture() {
        val cap = audioRefCapturer
        audioRefCapturer = null
        if (::alwaysOnVoiceWatcher.isInitialized) {
            alwaysOnVoiceWatcher.attachAudioRefCapturer(null)
        }
        liveAecTelemetryProvider = null
        isMusicAecCaptureActive = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { cap?.stop(notifyExternal = false) }
        }
        if (hasActiveMediaProjection) {
            hasActiveMediaProjection = false
            runCatching {
                startForegroundSafe(buildNotification("${_effectiveConnState.value.labelVi} | Mic rảnh tay sẵn sàng"))
            }
        }
    }

    private fun promoteForegroundMicIfNeeded() {
        val hasMicPerm = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (hasMicPerm) {
            startForegroundSafe(buildNotification("${_effectiveConnState.value.labelVi} | Mic rảnh tay sẵn sàng"))
        }
    }

    private fun startForegroundSafe(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val hasBtConnect = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
            val hasMicPerm = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            val baseType = if (hasBtConnect) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
            val withMicType = if (hasMicPerm && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                baseType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                baseType
            }
            val fullType = if (hasActiveMediaProjection) {
                withMicType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                withMicType
            }
            runCatching {
                startForeground(NOTIFICATION_ID, notification, fullType)
            }.onFailure {
                runCatching {
                    val dataWithMic = if (hasMicPerm && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    } else {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                    }
                    startForeground(NOTIFICATION_ID, notification, dataWithMic)
                }.onFailure {
                    runCatching {
                        startForeground(NOTIFICATION_ID, notification, baseType)
                    }.onFailure {
                        runCatching {
                            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                        }.onFailure {
                            runCatching { startForeground(NOTIFICATION_ID, notification) }
                        }
                    }
                }
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(CHANNEL_ID, "Dịch vụ Fadil HUD - DNT", NotificationManager.IMPORTANCE_LOW).apply {
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun updateNotificationThrottled(state: ConnectionState, data: TelemetryData) {
        val now = System.currentTimeMillis()
        if (now - lastNotificationUpdateMs >= 3000L) {
            lastNotificationUpdateMs = now
            updateNotificationNow(state, data)
        }
    }

    private fun updateNotificationNow(state: ConnectionState, data: TelemetryData) {
        val ect = data.coolantTempC?.let { "${it}°C" } ?: "--"
        val volt = data.voltageV?.let { String.format(Locale.US, "%.1fV", it) } ?: "--"
        val alertPrefix = if (data.alertLevel != AlertLevel.NORMAL && data.activeAlertText.isNotBlank()) {
            "⚠️ ${data.activeAlertText} | "
        } else {
            ""
        }
        val text = "$alertPrefix${state.labelVi} | Nước: $ect | Áp: $volt"
        if (text == lastNotificationText) return
        lastNotificationText = text
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching { manager.notify(NOTIFICATION_ID, buildNotification(text)) }
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_USER_EXPLICIT_OPEN, true),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val toggleOverlayIntent = PendingIntent.getService(
            this, 1, Intent(this, ObdForegroundService::class.java).setAction(ACTION_TOGGLE_OVERLAY),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 2, Intent(this, ObdForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_obd_notification)
            .setLargeIcon(notificationLargeIcon)
            .setContentTitle("Fadil HUD - DNT")
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "Ẩn/Hiện HUD", toggleOverlayIntent)
            .addAction(0, "Tạm ẩn 30s", PendingIntent.getService(this, 3, Intent(this, ObdForegroundService::class.java).setAction(ACTION_SNOOZE_OVERLAY), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .addAction(0, "Dừng", stopIntent)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "fadil_obd_hud_channel"
        private const val NOTIFICATION_ID = 1001

        const val ACTION_START = "com.fadil.obdhud.ACTION_START"
        const val ACTION_ACC_WAKE = "com.fadil.obdhud.ACTION_ACC_WAKE"
        @Volatile var isRunning: Boolean = false
        @Volatile var activeInstance: ObdForegroundService? = null
        const val ACTION_TOGGLE_DEMO = "com.fadil.obdhud.ACTION_TOGGLE_DEMO"
        @Volatile var lastAccWakeMs: Long = 0L
        @Volatile var lastAutoAccCheckPromptMs: Long = 0L
        @Volatile var onAccWakeAutoHideUi: (() -> Unit)? = null
        const val ACTION_STOP = "com.fadil.obdhud.ACTION_STOP"
        const val ACTION_TOGGLE_OVERLAY = "com.fadil.obdhud.ACTION_TOGGLE_OVERLAY"
        const val ACTION_SHOW_OVERLAY = "com.fadil.obdhud.ACTION_SHOW_OVERLAY"
        const val ACTION_REFRESH_OVERLAY = "com.fadil.obdhud.ACTION_REFRESH_OVERLAY"
        const val ACTION_PREVIEW_VISUALS = "com.fadil.obdhud.ACTION_PREVIEW_VISUALS"
        const val ACTION_REFRESH_PREFS = "com.fadil.obdhud.ACTION_REFRESH_PREFS"
        const val ACTION_RECONNECT = "com.fadil.obdhud.ACTION_RECONNECT"
        const val ACTION_RELOAD_VOICE_MODELS = "com.fadil.obdhud.ACTION_RELOAD_VOICE_MODELS"
        const val ACTION_TEST_TTS = "com.fadil.obdhud.ACTION_TEST_TTS"
        const val ACTION_TEST_GREETING = "com.fadil.obdhud.ACTION_TEST_GREETING"
        const val ACTION_VOICE_LISTEN = "com.fadil.obdhud.ACTION_VOICE_LISTEN"
        const val ACTION_PUSH_TO_TALK = "com.fadil.obdhud.ACTION_PUSH_TO_TALK"
        const val ACTION_PAUSE_VOICE_WATCH = "com.fadil.obdhud.ACTION_PAUSE_VOICE_WATCH"
        const val ACTION_RESUME_VOICE_WATCH = "com.fadil.obdhud.ACTION_RESUME_VOICE_WATCH"
        const val ACTION_SPEAK_TEXT = "com.fadil.obdhud.ACTION_SPEAK_TEXT"
        const val EXTRA_SPEAK_TEXT = "extra_speak_text"
        const val EXTRA_SPEAK_QUEUE = "extra_speak_queue"
        const val ACTION_APPLY_MOOD = "com.fadil.obdhud.ACTION_APPLY_MOOD"
        const val ACTION_SNOOZE_OVERLAY = "com.fadil.obdhud.ACTION_SNOOZE_OVERLAY"
        const val ACTION_PAUSE_AMBIENT_MIC = "com.fadil.obdhud.ACTION_PAUSE_AMBIENT_MIC"
        const val ACTION_RESUME_AMBIENT_MIC = "com.fadil.obdhud.ACTION_RESUME_AMBIENT_MIC"
        const val ACTION_START_MUSIC_AEC_CAPTURE = "com.fadil.obdhud.ACTION_START_MUSIC_AEC_CAPTURE"
        const val ACTION_STOP_MUSIC_AEC_CAPTURE = "com.fadil.obdhud.ACTION_STOP_MUSIC_AEC_CAPTURE"
        const val EXTRA_PROJECTION_RESULT_CODE = "extra_projection_result_code"
        const val EXTRA_PROJECTION_DATA = "extra_projection_data"
        @Volatile var isMusicAecCaptureActive: Boolean = false
        @Volatile var liveAecTelemetryProvider: (() -> com.fadil.obdhud.assistant.TwoChannelMusicAecEngine.AecTelemetry)? = null

        fun getMusicAecStatusSummary(): String {
            if (!isMusicAecCaptureActive) {
                return "Chưa kích hoạt — bật để cấp quyền thu luồng nhạc tham chiếu (Android 10+)"
            }
            val t = liveAecTelemetryProvider?.invoke()
            return if (t != null && t.active) {
                val erle = String.format(java.util.Locale.US, "%.1f", t.erleDb.coerceAtLeast(0f))
                "✅ Đang khử nhạc 2 kênh (Trễ EQ/Loa: ~${t.estimatedDelayMs}ms | Triệt vọng: -${erle} dB)"
            } else {
                "✅ Đã nối luồng nhạc tham chiếu — tự động trừ nhạc ngay khi phát Zing/YouTube"
            }
        }
    }
}
