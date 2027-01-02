package com.fadil.obdhud.alert

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioTrack
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import com.fadil.obdhud.assistant.CompanionMemoryStore
import com.fadil.obdhud.assistant.OnlineQuickLookupEngine
import com.fadil.obdhud.assistant.FadilMelodyHumEngine
import com.fadil.obdhud.assistant.OfflineVietnameseBrain
import com.fadil.obdhud.data.AlertLevel
import com.fadil.obdhud.data.DateReminderHelper
import com.fadil.obdhud.data.PrefsManager
import com.fadil.obdhud.data.TelemetryData
import com.fadil.obdhud.data.TtsVoicePreset
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.Normalizer
import java.util.Calendar
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Động cơ giọng nói tiếng Việt v2.0.1:
 * - Chào theo buổi (Sáng/Trưa/Chiều/Tối) + lời chúc bình an + nhắc thắt dây an toàn & kiểm tra cửa khi khởi động xe.
 * - Cảnh báo ngay nếu cảm biến BCM báo dây an toàn chưa thắt hoặc cửa đóng chưa chặt khi xe di chuyển.
 * - Cảnh báo nhiệt độ nước (Vàng/Đỏ + tăng nhiệt nhanh dT/dt), điện áp (yếu/quá áp), vòng tua cao & báo máy đủ ấm.
 * - AudioFocus AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK + Hysteresis + Cooldown chống đọc lặp.
 */
class TtsAlertEngine(
    context: Context,
    private val prefs: PrefsManager
) : TextToSpeech.OnInitListener {

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var tts: TextToSpeech? = createTtsEngine()
    private var isTtsReady = false
    private val companionMemory = CompanionMemoryStore(appContext)
    var onTtsSpeakingChanged: ((Boolean) -> Unit)? = null

    // Bộ chống tự nghe nhầm giọng chính mình (Self-Echo Guard)
    @Volatile var isSpeakingNow: Boolean = false
        private set(value) {
            field = value
            isAnyTtsSpeaking = value
        }
    @Volatile private var lastSpokenNorm: String = ""
    @Volatile private var lastSpokenEndMs: Long = 0L
    @Volatile private var lastSpokenStartMs: Long = 0L
    private val recentSpeechLock = Any()
    private val recentExactSpokenAtMs = LinkedHashMap<String, Long>(24, 0.75f, true)
    private val recentTemplateSpokenAtMs = LinkedHashMap<String, Long>(24, 0.75f, true)
    @Volatile private var wasInterruptedByBargeIn: Boolean = false
    @Volatile private var finalUtteranceId: String = ""

    private data class SpeechSegment(val isPoetry: Boolean, val lines: List<String>)
    private val pendingSegments = ArrayDeque<SpeechSegment>()
    private var delayedAfterMicRunnable: Runnable? = null
    private var pendingPrimerRunnable: Runnable? = null
    private val speechSessionSeq = AtomicLong(0L)
    @Volatile private var activePrimerTrack: AudioTrack? = null
    private val dspPrimerExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "Fadil-DspPrimer").apply { isDaemon = true }
    }
    private val primerReleaseRunnable = Runnable { releasePrimerTrack() }

    // Động cơ phát PCM nội bộ qua AudioTrack trực tiếp (giống cơ chế VietMap Live trên đầu OXPRO X360):
    // Tổng hợp WAV qua TextToSpeech.synthesizeToFile -> phát trực tiếp từ tiến trình app qua AudioTrack
    // với USAGE_ASSISTANCE_NAVIGATION_GUIDANCE + AudioFocus đồng bộ + mồi mở cổng DSP 140ms -> không bao giờ bị nhạc nuốt tiếng!
    private data class SynthTask(
        val file: File,
        val session: Long,
        val isFirst: Boolean,
        val isLast: Boolean,
        val fallbackText: String
    )
    private val synthTaskMap = ConcurrentHashMap<String, SynthTask>()
    @Volatile private var activeSpeechTrack: AudioTrack? = null
    @Volatile private var isPcmSpeechPlaying: Boolean = false
    private val pcmSpeechExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "Fadil-VietmapPcmVoice").apply { isDaemon = true }
    }

    private fun isAudioCurrentlyPlaying(): Boolean {
        return isPcmSpeechPlaying || activeSpeechTrack != null || runCatching { tts?.isSpeaking == true }.getOrDefault(false)
    }

    private fun stopActivePcmSpeech() {
        isPcmSpeechPlaying = false
        val trk = activeSpeechTrack
        activeSpeechTrack = null
        if (trk != null) {
            runCatching { trk.pause() }
            runCatching { trk.flush() }
            runCatching { trk.stop() }
            runCatching { trk.release() }
        }
        val stale = synthTaskMap.values.toList()
        synthTaskMap.clear()
        stale.forEach { runCatching { it.file.delete() } }
    }

    // Bộ chống nói đè lên cảnh báo giao thông Vietmap Live / bản đồ dẫn đường
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ttsStuckWatchdogRunnable = Runnable {
        if (!isSpeakingNow) return@Runnable
        val engineActuallySpeaking = isAudioCurrentlyPlaying()
        if (engineActuallySpeaking) {
            scheduleTtsStuckWatchdog(8_000L)
            return@Runnable
        }
        val hasNext = synchronized(pendingSegments) { pendingSegments.isNotEmpty() }
        if (hasNext) {
            speakNextSegment(TextToSpeech.QUEUE_FLUSH)
            return@Runnable
        }
        FadilMelodyHumEngine.stopSoftPoetryPad()
        isSpeakingNow = false
        lastSpokenEndMs = System.currentTimeMillis()
        onTtsSpeakingChanged?.invoke(false)
        abandonFocus()
    }
    private fun scheduleTtsStuckWatchdog(timeoutMs: Long) {
        mainHandler.removeCallbacks(ttsStuckWatchdogRunnable)
        mainHandler.postDelayed(ttsStuckWatchdogRunnable, timeoutMs.coerceIn(8_000L, 45_000L))
    }
    @Volatile private var utteranceStartedConfirmed: Boolean = false
    private val ttsStartVerifyRunnable = Runnable {
        if (!isSpeakingNow || utteranceStartedConfirmed || wasInterruptedByBargeIn) return@Runnable
        val engineActuallySpeaking = isAudioCurrentlyPlaying()
        if (!engineActuallySpeaking) {
            // Google TTS nhận lệnh SUCCESS nhưng không chịu phát sau 2.4s -> tự hồi sinh và đọc lại ngay!
            handleAsyncTtsError()
        }
    }
    private fun scheduleTtsStartVerify() {
        utteranceStartedConfirmed = false
        mainHandler.removeCallbacks(ttsStartVerifyRunnable)
        mainHandler.postDelayed(ttsStartVerifyRunnable, 2_400L)
    }
    private fun cancelTtsStuckWatchdog() {
        mainHandler.removeCallbacks(ttsStuckWatchdogRunnable)
        mainHandler.removeCallbacks(ttsStartVerifyRunnable)
    }
    @Volatile private var isExternalNavSpeaking: Boolean = false
    @Volatile private var lastExternalNavAudioMs: Long = 0L
    private data class DeferredSpeech(val message: String, val queueAdd: Boolean, val expiresAtMs: Long)
    @Volatile private var deferredAfterNav: DeferredSpeech? = null
    private val deferredNavRunnable = object : Runnable {
        override fun run() {
            val pending = deferredAfterNav ?: return
            val now = System.currentTimeMillis()
            if (now > pending.expiresAtMs) {
                deferredAfterNav = null
                return
            }
            if (isExternalNavBusy(now)) {
                mainHandler.postDelayed(this, 600L)
                return
            }
            deferredAfterNav = null
            speak(pending.message, force = false, queueAdd = pending.queueAdd)
        }
    }
    private val navPlaybackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            val now = System.currentTimeMillis()
            // Bỏ qua sự kiện playback trong lúc chính Fadil đang nói hoặc vừa dứt tiếng < 1.8s (tránh tự nhận mình là app dẫn đường khác)
            if (isSpeakingNow || (lastSpokenEndMs > 0L && now - lastSpokenEndMs < 1_800L)) {
                isExternalNavSpeaking = false
                return
            }
            val list = configs ?: emptyList()
            val extNavActive = list.any { cfg ->
                val usage = cfg.audioAttributes.usage
                usage == AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
            }
            if (extNavActive) {
                isExternalNavSpeaking = true
                lastExternalNavAudioMs = now
            } else if (isExternalNavSpeaking) {
                isExternalNavSpeaking = false
                lastExternalNavAudioMs = now
            }
        }
    }

    init {
        runCatching { audioManager.registerAudioPlaybackCallback(navPlaybackCallback, mainHandler) }
    }

    private fun isExternalNavBusy(now: Long = System.currentTimeMillis()): Boolean {
        // Tự nhả cờ sau 6 giây đề phòng HAL đầu Android FYT không bắn callback kết thúc
        if (isExternalNavSpeaking) {
            if (lastExternalNavAudioMs > 0L && (now - lastExternalNavAudioMs) > 6_000L) {
                isExternalNavSpeaking = false
            } else {
                return true
            }
        }
        if (lastExternalNavAudioMs > 0L && (now - lastExternalNavAudioMs) < 1_800L) return true
        return false
    }

    // 2 cấu hình AudioAttributes đảm bảo LUÔN phát ra loa xe OXPRO X360 (tuyệt đối không dùng USAGE_ALARM vì MCU FYT hay tắt tiếng kênh báo thức):
    // - Hạ nhạc (0%..99%): USAGE_ASSISTANCE_NAVIGATION_GUIDANCE (kênh Navi Mix độc lập, luôn ra loa rõ nét trên đầu OXPRO/FYT)
    // - Không hạ nhạc (tắt hoặc 100%): USAGE_MEDIA không xin AudioFocus (hòa tiếng trực tiếp ở 100%, không kích hoạt Navi Mix)
    private val audioAttrsNavGuide = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private val audioAttrsMediaNoDuck = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private val focusRequestTransientPause = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(audioAttrsNavGuide)
        .setAcceptsDelayedFocusGain(false)
        .setOnAudioFocusChangeListener { }
        .build()

    private val focusRequestTransientDuck = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(audioAttrsNavGuide)
        .setAcceptsDelayedFocusGain(false)
        .setOnAudioFocusChangeListener { }
        .build()

    private val duckLock = Any()
    @Volatile var isMusicDuckedNow: Boolean = false
        private set
    private var activeFocusRequest: AudioFocusRequest? = null
    private var lastAppliedAudioAttrs: AudioAttributes? = null
    private var savedPreDuckMusicVol: Int = -1
    private var duckedTargetMusicVol: Int = -1

    private var ectAlertState: AlertLevel = AlertLevel.NORMAL
    private var lastEctSpokenMs: Long = 0L
    private var lastRapidHeatSpokenMs: Long = 0L
    private var lastCustomPidSpokenMs: Long = 0L

    private var voltRunningLowActive = false
    private var voltOverActive = false
    private var voltAccLowActive = false
    private var lastVoltSpokenMs: Long = 0L
    private var lowVoltConsecutiveHits = 0

    private var highRpmHits = 0
    private var lastHighRpmSpokenMs = 0L
    private var overspeedHits = 0
    private var overspeedActive = false
    private var lastOverspeedSpokenMs = 0L
    private var headlightRemindedThisTrip = false
    private var exitFarewellSpokenThisTrip = false
    private var wasDrivingEngineOn = false
    private var engineOffStreak = 0
    private var lastExitFarewellMs = 0L

    private var startedCold = false
    private var warmupAnnounced = false

    // Trạng thái chào khởi động & nhắc an toàn đầu chuyến
    private var greetingSpokenThisTrip = false
    private var lastGreetingSpokenMs = 0L
    private var startupVitalsAnnouncedThisTrip = false
    private var engineRunningStartMs = 0L
    private var accSleepTimeMs = 0L
    private var pendingStandaloneGreeting = false
    private var pendingStandaloneData: TelemetryData? = null
    private var pendingRetrySpeech: String? = null
    @Volatile private var lastActiveSpeechForRetry: String? = null
    @Volatile private var ttsAsyncErrorRetryCount: Int = 0
    private var ttsInitRetryCount = 0
    private var rolloffReminderSpokenThisTrip = false
    private var handbrakeDragStartMs = 0L
    private var handbrakeWarnedThisTrip = false
    private var accOnlyStartMs = 0L
    private var accDrainWarnedThisSession = false
    private var lastRoughRoadWarnMs = 0L
    private var lastHandledRoughRoadEventMs = 0L
    private var hadObdThisTrip = false
    private var obdLostStartMs = 0L
    private var obdDisconnectWarnedThisTrip = false
    private var lastSeatbeltSpokenMs = 0L
    private var lastDoorSpokenMs = 0L
    private var engineStoppedSinceMs = 0L
    private var engineWasRunningThisTrip = false
    private var lightsLeftOnWarned = false
    private var lastDownhillSpokenMs = 0L
    private var crankingWarnedThisTrip = false
    private var maintenanceWarnedThisTrip = false
    private var fanFailStartMs = 0L
    private var lastFanTempC = 0
    private var lastFanWarnMs = 0L
    private var thermostatWarnedThisTrip = false
    private var lastOilTempWarnMs = 0L
    private var acPressureLowHits = 0
    private var acPressureHighHits = 0
    private var lastAcPressWarnMs = 0L
    private var coldRevWarnedThisTrip = false
    private var longDownhillLStartMs = 0L
    private var lastDownhillRemindMs = 0L
    private var lastCvtHotWarnMs = 0L
    private var fuelLowWarnedThisTrip = false
    private var fuelCriticalWarnedThisTrip = false
    private var startedColdThisTrip = false
    private var warmupReadySpokenThisTrip = false
    private var lastHighIatWarnMs = 0L
    private var coolingFanWarnedThisTrip = false
    private var catalystHotWarnedThisTrip = false
    private var misfireWarnedThisTrip = false
    private var lastTimingKnockWarnMs = 0L
    private var o2SensorWarnedThisTrip = false
    private var misfireHistoryWarnedThisTrip = false
    private var knockHighHits = 0
    private var lastKnockSensorWarnMs = 0L
    private var mapIdleHighHits = 0
    private var mapLeakWarnedThisTrip = false
    private var mafZeroHits = 0
    private var mafWarnedThisTrip = false
    private var o2S2MinCruise = Double.MAX_VALUE
    private var o2S2MaxCruise = Double.MIN_VALUE
    private var o2S2CruiseSamples = 0
    private var catEfficiencyWarnedThisTrip = false
    private var clearResetNotifiedThisTrip = false
    private var evapStuckZeroSamples = 0
    private var evapWarnedThisTrip = false
    private var tpsIdleHighHits = 0
    private var tpsDirtyWarnedThisTrip = false
    private var slowWarmupWarnedThisTrip = false
    private var lastAcWarnMs = 0L
    private var fuelTrimAbnormalHits = 0
    private var lastFuelTrimWarnMs = 0L
    private var lastFatigueWarnMs = 0L
    private var lastOverheatGuideMs = 0L
    private var lastCooldownAssistMs = 0L
    private var lastIdlingAlertMs = 0L
    private var cvtSlipStartMs = 0L
    private var lastCvtSlipWarnMs = 0L
    private var lastColdRpmWarnMs = 0L
    private var gpsDownhillStartMs = 0L
    private var lastGpsDownhillWarnMs = 0L
    private var steepDownhillStartMs = 0L
    private var lastSteepDownhillWarnMs = 0L
    private var prevSlopeForDownhill = 0.0
    private var longPassStartMs = 0L
    private var longPassQualified = false
    private var lastMountainPraiseMs = 0L
    private var lastImuCoachMs = 0L
    private var lastHeadUnitOverheatMs = 0L
    private var lastLowFuelWarnMs = 0L
    private var criticalFuelWarnedThisTrip = false
    private var lastFreshAirWarnMs = 0L
    private var hotCabinRemindedThisTrip = false
    private var coldFogRemindedThisTrip = false

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            isTtsReady = false
            if ((pendingStandaloneGreeting || !pendingRetrySpeech.isNullOrBlank()) && ttsInitRetryCount < 3) {
                ttsInitRetryCount++
                mainHandler.postDelayed({ reinitTtsEngine() }, 3_000L)
            }
            return
        }
        ttsInitRetryCount = 0
        val engine = tts ?: return
        val langResult = engine.setLanguage(Locale("vi", "VN"))
        isTtsReady = langResult != TextToSpeech.LANG_MISSING_DATA &&
            langResult != TextToSpeech.LANG_NOT_SUPPORTED
        applyAudioAttributesIfNeeded(engine, selectAudioAttributesForDuckMode())
        applyVoiceSettings()
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                if (wasInterruptedByBargeIn) return
                utteranceStartedConfirmed = true
                mainHandler.removeCallbacks(ttsStartVerifyRunnable)
                isSpeakingNow = true
                lastSpokenStartMs = System.currentTimeMillis()
                onTtsSpeakingChanged?.invoke(true)
            }
            override fun onDone(utteranceId: String?) {
                if (utteranceId != null && utteranceId.startsWith("SYNTH_")) {
                    val task = synthTaskMap.remove(utteranceId) ?: return
                    if (wasInterruptedByBargeIn || task.session != speechSessionSeq.get()) {
                        runCatching { task.file.delete() }
                        return
                    }
                    utteranceStartedConfirmed = true
                    mainHandler.removeCallbacks(ttsStartVerifyRunnable)
                    runCatching { pcmSpeechExecutor.execute { playSynthesizedWavDirect(task) } }
                    return
                }
                if (finalUtteranceId.isNotBlank() && utteranceId != null && utteranceId != finalUtteranceId) {
                    return
                }
                finishCurrentSpeechSegment()
            }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                if (utteranceId != null && utteranceId.startsWith("SYNTH_")) {
                    handleSynthFallbackError(utteranceId)
                    return
                }
                val baseId = finalUtteranceId.substringBeforeLast('_')
                if (finalUtteranceId.isNotBlank() && utteranceId != null &&
                    utteranceId != finalUtteranceId && (baseId.isBlank() || !utteranceId.startsWith(baseId))
                ) return
                handleAsyncTtsError()
            }
            override fun onError(utteranceId: String?, errorCode: Int) {
                if (utteranceId != null && utteranceId.startsWith("SYNTH_")) {
                    handleSynthFallbackError(utteranceId)
                    return
                }
                val baseId = finalUtteranceId.substringBeforeLast('_')
                if (finalUtteranceId.isNotBlank() && utteranceId != null &&
                    utteranceId != finalUtteranceId && (baseId.isBlank() || !utteranceId.startsWith(baseId))
                ) return
                handleAsyncTtsError()
            }
            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                if (utteranceId != null && utteranceId.startsWith("SYNTH_")) {
                    synthTaskMap.remove(utteranceId)?.let { runCatching { it.file.delete() } }
                    return
                }
                if (finalUtteranceId.isNotBlank() && utteranceId != null && utteranceId != finalUtteranceId) return
                cancelTtsStuckWatchdog()
                synchronized(pendingSegments) { pendingSegments.clear() }
                FadilMelodyHumEngine.stopSoftPoetryPad()
                isSpeakingNow = false
                lastSpokenEndMs = System.currentTimeMillis()
                onTtsSpeakingChanged?.invoke(false)
                abandonFocus()
            }
        })
        if (isTtsReady) {
            val retry = pendingRetrySpeech
            if (!retry.isNullOrBlank()) {
                pendingRetrySpeech = null
                speak(retry, force = true, queueAdd = false)
            }
            if (pendingStandaloneGreeting) {
                pendingStandaloneGreeting = false
                triggerStandaloneStartupGreetingIfNeeded(pendingStandaloneData)
            }
        }
    }

    private fun activeOwnerName(): String = prefs.resolveActiveOwnerName(appContext)

    fun buildGreetingMessage(data: TelemetryData? = null): String {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val period = when (hour) {
            in 5..10 -> "buổi sáng"
            in 11..13 -> "buổi trưa"
            in 14..17 -> "buổi chiều"
            else -> "buổi tối"
        }
        val name = activeOwnerName()
        val healthPart = buildString {
            val v = data?.voltageV ?: com.fadil.obdhud.obd.FytSyuCanbusBridge.getFreshBatteryVolt()
            val ect = data?.coolantTempC
            val fuelPct = data?.fuelLevelPct
            if (v != null && v > 5.0) {
                val vStr = String.format(Locale.US, "%.1f", v).replace(".", " phẩy ")
                append(" Điện áp $vStr vôn.")
            }
            if (ect != null) {
                append(" Nước làm mát $ect độ.")
            }
            if (fuelPct != null) {
                val rangeKm = ((fuelPct / 100.0) * 32.0 / 6.8 * 100.0).toInt().coerceAtLeast(0)
                if (rangeKm > 0) {
                    append(" Xăng còn $fuelPct phần trăm, đi được khoảng $rangeKm cây.")
                } else {
                    append(" Xăng còn $fuelPct phần trăm.")
                }
            }
        }
        if (data?.coolantTempC != null && data.voltageV != null && data.fuelLevelPct != null) {
            startupVitalsAnnouncedThisTrip = true
        }
        val weatherWish = OnlineQuickLookupEngine.getCachedWeatherWish()
        val weatherSuffix = if (weatherWish.isNotBlank()) " $weatherWish" else ""
        val custom = prefs.customGreetingTemplate.trim()
        if (custom.isNotBlank()) {
            val hasWeatherTag = custom.contains("{thoitiet}")
            val rendered = custom
                .replace("{buoi}", period)
                .replace("{ten}", name)
                .replace("{xe}", healthPart.trim())
                .replace("{thoitiet}", weatherWish)
                .replace(REGEX_WHITESPACE, " ")
                .trim()
            return if (!hasWeatherTag && weatherWish.isNotBlank()) "$rendered $weatherWish" else rendered
        }
        if (prefs.companionModeEnabled) {
            return (companionMemory.buildSmartStartupGreeting(name, healthPart) + weatherSuffix).trim()
        }
        return "Chào $period vui vẻ nha $name!$healthPart$weatherSuffix Mình thắt dây an toàn, kiểm tra cửa xe rồi lên đường thôi, chúc $name lái thật êm và bình an nhé!"
    }

    private fun buildMaintenanceAndDateReminders(data: TelemetryData? = null): String {
        val reminders = mutableListOf<String>()
        if (prefs.dateCountdownEnabled) {
            DateReminderHelper.buildDueVoiceReminder("đăng kiểm", prefs.inspectionDueDate)?.let { reminders.add(it) }
            DateReminderHelper.buildDueVoiceReminder("bảo hiểm trách nhiệm dân sự", prefs.insuranceDueDate)?.let { reminders.add(it) }
        }
        if (prefs.maintenanceReminderEnabled) {
            val odo = prefs.totalOdoKm
            val oilUsed = odo - prefs.lastOilChangeKm
            val oilRemain = (prefs.oilIntervalKm - oilUsed).toInt()
            val cvtUsed = odo - prefs.lastCvtChangeKm
            val cvtRemain = (prefs.cvtIntervalKm - cvtUsed).toInt()

            when {
                oilUsed >= prefs.oilIntervalKm -> {
                    reminders.add("Xe đã chạy quá ${prefs.oilIntervalKm} ki-lô-mét từ lần thay dầu máy gần nhất, nên thay nhớt 5W-30 và lọc dầu sớm.")
                }
                oilRemain in 1..500 -> {
                    reminders.add("Còn khoảng $oilRemain ki-lô-mét nữa là đến kỳ thay dầu máy định kỳ.")
                }
            }
            when {
                cvtUsed >= prefs.cvtIntervalKm -> {
                    reminders.add("Đã đến hạn kiểm tra và thay dầu hộp số CVT chuẩn NS-3.")
                }
                cvtRemain in 1..1000 -> {
                    reminders.add("Còn khoảng $cvtRemain ki-lô-mét nữa là đến mốc thay dầu hộp số CVT.")
                }
            }

            // Thư viện mốc bảo dưỡng định kỳ VinFast Fadil (1 vạn: đảo lốp & lọc gió, 2 vạn: má phanh & dầu phanh, 4 vạn: bugi & nước làm mát)
            if (odo >= 5000f && reminders.size < 2) {
                val mod10k = (odo % 10_000f).toInt()
                val mod20k = (odo % 20_000f).toInt()
                val mod40k = (odo % 40_000f).toInt()
                when {
                    mod40k in 9_600..9_999 || mod40k in 0..400 ->
                        reminders.add("Gần mốc bảo dưỡng lớn 4 vạn cây: nhớ kiểm tra bugi, nước làm mát Dex-Cool và dây curoa tổng.")
                    mod20k in 9_600..9_999 || mod20k in 0..400 ->
                        reminders.add("Gần mốc 2 vạn cây: nên kiểm tra độ mòn má phanh, dầu phanh DOT4 và vệ sinh họng ga.")
                    mod10k in 9_600..9_999 || mod10k in 0..400 ->
                        reminders.add("Gần mốc 1 vạn cây: nên đảo lốp 4 bánh, xịt hoặc thay lọc gió động cơ và lọc gió điều hòa.")
                }
            }
        }
        return reminders.joinToString(" ")
    }

    /**
     * Phát lời chào, lời chúc & nhắc nhở cơ bản (kèm hạn đăng kiểm / bảo hiểm / bảo dưỡng)
     * ngay khi khởi động màn hình xe, kể cả khi chưa cắm hoặc chưa kết nối OBD2.
     */
    fun onAccSleep() {
        if (accSleepTimeMs == 0L) {
            accSleepTimeMs = System.currentTimeMillis()
        }
    }

    /**
     * Trả về thời gian đã ngủ ACC tính tới thời điểm mở khóa `wakeEventMs` (ms),
     * hoặc -1L nếu chưa từng ghi nhận sự kiện tắt khóa trước đó.
     */
    fun peekElapsedSinceAccSleep(wakeEventMs: Long = System.currentTimeMillis()): Long {
        val sleepAt = accSleepTimeMs
        if (sleepAt <= 0L) return -1L
        return (wakeEventMs - sleepAt).coerceAtLeast(0L)
    }

    /**
     * Gọi khi màn hình OXPRO X360 tỉnh dậy từ chế độ ngủ ACC (mở chìa khóa xe).
     * Chống nuốt lời chào khi đề nổ sụt áp chớp màn hình & chống chào lặp 2 lần liên tiếp.
     * @return true nếu lời chào đã được phát (hoặc xếp hàng chờ TTS sẵn sàng).
     */
    fun onAccWake(
        data: TelemetryData? = null,
        forceAfterSuspend: Boolean = false,
        sleptMsBeforeWake: Long = peekElapsedSinceAccSleep()
    ): Boolean {
        if (!prefs.startupGreetingEnabled) return false
        val now = System.currentTimeMillis()
        val sleptLongEnough = when {
            forceAfterSuspend -> true
            sleptMsBeforeWake >= 5_000L -> true
            // Nếu chưa từng chào chuyến này (khởi động nguội / mở dịch vụ lần đầu) thì cho phép chào ngay
            !greetingSpokenThisTrip && sleptMsBeforeWake < 0L -> true
            else -> false
        }
        if (!sleptLongEnough) return false
        // Chống chào lặp 2 lần trong vòng 30 giây (trừ khi thực sự vừa ngủ sâu S3 trở lại)
        if (lastGreetingSpokenMs > 0L && now - lastGreetingSpokenMs < 30_000L && !forceAfterSuspend) return false
        accSleepTimeMs = 0L
        greetingSpokenThisTrip = false
        startupVitalsAnnouncedThisTrip = false
        engineRunningStartMs = 0L
        maintenanceWarnedThisTrip = false
        headlightRemindedThisTrip = false
        lastOilTempWarnMs = 0L
        coldRevWarnedThisTrip = false
        acPressureLowHits = 0
        acPressureHighHits = 0
        longDownhillLStartMs = 0L
        fuelLowWarnedThisTrip = false
        fuelCriticalWarnedThisTrip = false
        startedColdThisTrip = false
        warmupReadySpokenThisTrip = false
        coolingFanWarnedThisTrip = false
        catalystHotWarnedThisTrip = false
        misfireWarnedThisTrip = false
        o2SensorWarnedThisTrip = false
        misfireHistoryWarnedThisTrip = false
        knockHighHits = 0
        mapIdleHighHits = 0
        mapLeakWarnedThisTrip = false
        mafZeroHits = 0
        mafWarnedThisTrip = false
        o2S2MinCruise = Double.MAX_VALUE
        o2S2MaxCruise = Double.MIN_VALUE
        o2S2CruiseSamples = 0
        catEfficiencyWarnedThisTrip = false
        clearResetNotifiedThisTrip = false
        evapStuckZeroSamples = 0
        evapWarnedThisTrip = false
        tpsIdleHighHits = 0
        tpsDirtyWarnedThisTrip = false
        slowWarmupWarnedThisTrip = false
        exitFarewellSpokenThisTrip = false
        wasDrivingEngineOn = false
        engineOffStreak = 0
        lastGreetingSpokenMs = 0L
        return triggerStandaloneStartupGreetingIfNeeded(data)
    }

    fun triggerStandaloneStartupGreetingIfNeeded(data: TelemetryData? = null): Boolean {
        if (!prefs.startupGreetingEnabled) return false
        val now = System.currentTimeMillis()
        if (greetingSpokenThisTrip || (lastGreetingSpokenMs > 0L && now - lastGreetingSpokenMs < 120_000L)) return false
        // Không nói đè khi đang nghe điện thoại
        val audioMode = runCatching { audioManager.mode }.getOrDefault(AudioManager.MODE_NORMAL)
        val btScoActive = runCatching { audioManager.isBluetoothScoOn }.getOrDefault(false)
        if (audioMode == AudioManager.MODE_IN_CALL || audioMode == AudioManager.MODE_RINGTONE ||
            (audioMode == AudioManager.MODE_IN_COMMUNICATION && btScoActive)
        ) {
            return false
        }
        if (!isTtsReady || tts == null) {
            pendingStandaloneGreeting = true
            pendingStandaloneData = data
            if (tts == null) reinitTtsEngine()
            return false
        }
        greetingSpokenThisTrip = true
        lastGreetingSpokenMs = now
        val greeting = buildGreetingMessage(data)
        val reminderPart = if ((prefs.maintenanceReminderEnabled || prefs.dateCountdownEnabled) && !maintenanceWarnedThisTrip) {
            val text = buildMaintenanceAndDateReminders(data)
            if (text.isNotBlank()) maintenanceWarnedThisTrip = true
            text
        } else {
            ""
        }
        val fullMsg = if (reminderPart.isNotBlank()) "$greeting $reminderPart" else greeting
        // Dùng force = true vì đã kiểm tra startupGreetingEnabled & cuộc gọi ở trên,
        // tránh việc tắt ttsEnabled (cảnh báo OBD2) làm mất luôn lời chào mở khóa!
        speak(fullMsg, force = true)
        return true
    }

    var onAlertSpoken: ((message: String, urgent: Boolean) -> Unit)? = null
    @Volatile
    private var inEvaluateAlert: Boolean = false

    private fun isBenignNonAlertSpeech(message: String): Boolean {
        val low = message.lowercase(Locale("vi", "VN"))
        return low.contains("lăn bánh thôi") ||
            low.contains("máy em ấm ngon rồi") ||
            low.contains("máy và dầu đã ấm đều") ||
            low.contains("thông số khởi động") ||
            low.startsWith("chào buổi") ||
            low.startsWith("chào mừng") ||
            low.contains("chúc ông chủ") ||
            low.contains("chúc anh")
    }

    fun evaluateAndAlert(data: TelemetryData): Pair<AlertLevel, String> {
        inEvaluateAlert = true
        return try {
            evaluateAndAlertInternal(data)
        } finally {
            inEvaluateAlert = false
        }
    }

    private fun evaluateAndAlertInternal(data: TelemetryData): Pair<AlertLevel, String> {
        val now = System.currentTimeMillis()
        val cooldownMs = prefs.alertCooldownSec * 1000L

        var overallLevel = AlertLevel.NORMAL
        val activeMessages = mutableListOf<String>()

        val rpm = data.rpm
        val speed = data.speedKmh ?: 0
        val isEngineRunning = (rpm ?: 0) > 450
        val isVehicleActive = isEngineRunning || (data.isOxproStandalone && speed >= 5)

        // 0A-bis. Cảnh báo bật điện ngồi chờ ACC không nổ máy quá 10 phút (tránh cạn bình DIN45)
        if (!data.isOxproStandalone) {
            if (!isEngineRunning && data.voltageV != null) {
                if (accOnlyStartMs == 0L) accOnlyStartMs = now
                val accElapsed = now - accOnlyStartMs
                val lowAccVolt = data.voltageV < prefs.voltAccMin.toDouble() && accElapsed >= 60_000L
                if (!accDrainWarnedThisSession && (accElapsed >= 10 * 60_000L || lowAccVolt)) {
                    accDrainWarnedThisSession = true
                    if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                    activeMessages.add("Cẩn thận cạn ắc quy (ACC)")
                    speak("${activeOwnerName()} ơi, xe đang bật điện chờ mà chưa nổ máy khá lâu rồi, cẩn thận cạn bình ắc quy khó đề — nổ máy vài phút hoặc tắt hẳn khóa nếu còn chờ lâu nhé!")
                }
            } else if (isEngineRunning) {
                accOnlyStartMs = 0L
                accDrainWarnedThisSession = false
            }
        }

        // Reset trạng thái chuyến mới nếu tắt máy / dừng hẳn (cả chế độ không OBD2) > 2 phút
        if (!isVehicleActive) {
            if (engineStoppedSinceMs == 0L) engineStoppedSinceMs = now
            if (now - engineStoppedSinceMs > 120_000L) {
                greetingSpokenThisTrip = false
                startupVitalsAnnouncedThisTrip = false
                engineRunningStartMs = 0L
                rolloffReminderSpokenThisTrip = false
                handbrakeDragStartMs = 0L
                handbrakeWarnedThisTrip = false
        accOnlyStartMs = 0L
        accDrainWarnedThisSession = false
        hadObdThisTrip = false
        obdLostStartMs = 0L
        obdDisconnectWarnedThisTrip = false
                crankingWarnedThisTrip = false
        thermostatWarnedThisTrip = false
        fanFailStartMs = 0L
        fuelTrimAbnormalHits = 0
        cvtSlipStartMs = 0L
                maintenanceWarnedThisTrip = false
                criticalFuelWarnedThisTrip = false
                hotCabinRemindedThisTrip = false
                coldFogRemindedThisTrip = false
                lastFreshAirWarnMs = 0L
            }
            val vStop = data.voltageV ?: com.fadil.obdhud.obd.FytSyuCanbusBridge.getFreshBatteryVolt()
            val canLightsOn = com.fadil.obdhud.obd.FytSyuCanbusBridge.getFreshHeadlightsOn()
            if (!isEngineRunning && engineWasRunningThisTrip && !lightsLeftOnWarned) {
                if (canLightsOn == true && engineStoppedSinceMs > 0L && (now - engineStoppedSinceMs >= 4_000L)) {
                    lightsLeftOnWarned = true
                    OfflineVietnameseBrain.recordCarHealthSymptom(
                        title = "Quên tắt đèn xe khi đã tắt máy (MAIN[4]=1)",
                        technicalDetail = "Cảm biến đèn pha/ILL từ đầu OXPRO báo đèn xe vẫn đang bật sau khi tắt động cơ. Nhớ xoay công tắc tắt đèn trước khi rời xe để tránh cạn bình ắc quy."
                    )
                    speak("${activeOwnerName()} ơi mình tắt máy rồi nhưng đèn xe vẫn đang bật kìa, nhớ tắt đèn kẻo hết bình ắc quy nhé!")
                } else if (!data.isOxproStandalone && vStop != null && vStop in 5.0..11.8) {
                    lightsLeftOnWarned = true
                    val vStr = String.format(Locale.US, "%.1f", vStop).replace(".", " phẩy ")
                    val lightNote = if (canLightsOn == false) {
                        "đèn pha đã tắt nhưng điện áp tụt xuống $vStr vôn, xem giúp em có thiết bị nào rút điện hoặc bình DIN45 đã yếu không nhé!"
                    } else {
                        "điện em tụt xuống $vStr vôn nè, xem giúp em có quên tắt đèn xe hay thiết bị nào không nhé!"
                    }
                    OfflineVietnameseBrain.recordCarHealthSymptom(
                        title = "Tụt điện ắc quy khi tắt máy ($vStr vôn)",
                        technicalDetail = "Điện áp ắc quy sau khi tắt máy tụt xuống $vStr vôn (mức khỏe chuẩn từ 12 phẩy 2 đến 12 phẩy 7 vôn khi bật khóa phụ kiện)."
                    )
                    speak("${activeOwnerName()} ơi, tắt máy rồi mà $lightNote")
                }
            }
        } else {
            engineStoppedSinceMs = 0L
            engineWasRunningThisTrip = true
            lightsLeftOnWarned = false
        }

        // 0A. Lời chào + Lời chúc + Nhắc an toàn ngay khi đề nổ máy (tránh lặp lại nếu vừa chào lúc mở màn)
        if (isEngineRunning) {
            if (engineRunningStartMs == 0L) engineRunningStartMs = now
        } else {
            engineRunningStartMs = 0L
        }
        if (prefs.startupGreetingEnabled && isEngineRunning && !greetingSpokenThisTrip && (now - lastGreetingSpokenMs >= 120_000L)) {
            greetingSpokenThisTrip = true
            lastGreetingSpokenMs = now
            speak(buildGreetingMessage(data))
        }

        // 0A2. Báo cáo nhanh các thông số sống còn sau khi nổ máy ~5 giây (nếu lời chào lúc mở màn chưa kịp có đủ số OBD2)
        if (prefs.startupGreetingEnabled && isEngineRunning && !startupVitalsAnnouncedThisTrip &&
            !data.isOxproStandalone && engineRunningStartMs > 0L && (now - engineRunningStartMs >= 5_000L) &&
            (now - lastGreetingSpokenMs >= 6_000L) && data.coolantTempC != null && data.voltageV != null
        ) {
            startupVitalsAnnouncedThisTrip = true
            val ect0 = data.coolantTempC!!
            val v0 = data.voltageV!!
            val vStr0 = String.format(Locale.US, "%.1f", v0).replace(".", " phẩy ")
            val parts = mutableListOf<String>()
            parts.add("nước làm mát $ect0 độ")
            parts.add("điện áp $vStr0 vôn")
            data.oilTempC?.let { oil ->
                parts.add("dầu máy ${oil.toInt()} độ")
            }
            data.fuelLevelPct?.let { fPct ->
                val km = ((fPct / 100.0) * 32.0 / 6.8 * 100.0).toInt().coerceAtLeast(0)
                if (km > 0) {
                    parts.add("xăng còn $fPct phần trăm đi được khoảng $km cây số")
                } else {
                    parts.add("xăng còn $fPct phần trăm")
                }
            }
            val issues = mutableListOf<String>()
            if (ect0 >= 98) issues.add("nước làm mát đang hơi cao")
            if (v0 < 12.2 || v0 > 15.0) issues.add("điện áp cần chú ý")
            if ((data.fuelLevelPct ?: 100) <= 18) issues.add("xăng sắp cạn nhớ ghé cây xăng")
            val tail = if (issues.isEmpty()) {
                "Mọi thông số đều ổn định, ${activeOwnerName()} yên tâm lên đường nhé!"
            } else {
                "Lưu ý ${issues.joinToString(" và ")} nha ${activeOwnerName()}!"
            }
            speak("Thông số khởi động: ${parts.joinToString(", ")}. $tail", queueAdd = true)
        }

        // 0B. Cảnh báo Cửa đóng chưa chặt (nếu đọc được từ cảm biến BCM/IPC khi xe đang chạy)
        if (data.doorAjar == true && (speed >= 5 || isEngineRunning)) {
            overallLevel = AlertLevel.DANGER
            activeMessages.add("Cửa đóng chưa chặt!")
            if (now - lastDoorSpokenMs >= 15_000L) {
                speak("${activeOwnerName()} ơi có cửa xe đóng chưa chặt kìa, tấp lề đóng lại cho an toàn ngay nhé!", urgent = true)
                lastDoorSpokenMs = now
            }
        }

        // 0C. Cảnh báo Dây an toàn chưa thắt (nếu đọc được từ cảm biến BCM/IPC khi xe chạy >= 8 km/h)
        if (data.seatbeltUnbuckled == true && speed >= 8) {
            if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
            activeMessages.add("Chưa thắt dây an toàn")
            if (now - lastSeatbeltSpokenMs >= 25_000L) {
                speak("${activeOwnerName()} ơi quên thắt dây an toàn rồi kìa, cài dây vào cho yên tâm nhé!")
                lastSeatbeltSpokenMs = now
            }
        } else if (prefs.rolloffReminderEnabled && !rolloffReminderSpokenThisTrip && speed >= 5 && data.seatbeltUnbuckled == null) {
            // Dự phòng thông minh khi adapter không có SW-CAN: nhắc nhẹ 1 lần duy nhất lúc xe vừa lăn bánh
            rolloffReminderSpokenThisTrip = true
            if (!prefs.startupGreetingEnabled) {
                speak("Lăn bánh thôi ${activeOwnerName()} ơi! Nhớ thắt dây an toàn, hạ hết phanh tay và kiểm tra cửa đóng chặt rồi nhé!")
            }
        }

        // 0C-bis. Cảnh báo gián tiếp quên hạ phanh tay (đi chậm 5-25 km/h, đường phẳng < 2.2%, tải máy >= 45% kéo dài >= 15s)
        if (!data.isOxproStandalone && !handbrakeWarnedThisTrip) {
            val loadNow = data.engineLoadPct ?: 0.0
            val slopeAbs = kotlin.math.abs(data.slopePct ?: 0.0)
            val rpmCheck = rpm ?: 0
            val suspectHandbrakeDrag = speed in 5..25 && loadNow >= 45.0 && slopeAbs < 2.2 && rpmCheck in 1100..2600
            if (suspectHandbrakeDrag) {
                if (handbrakeDragStartMs == 0L) handbrakeDragStartMs = now
                if (now - handbrakeDragStartMs >= 15_000L) {
                    handbrakeWarnedThisTrip = true
                    if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                    activeMessages.add("Kiểm tra phanh tay")
                    speak("${activeOwnerName()} ơi, xe đang hơi nặng máy bất thường lúc đi chậm — kiểm tra nhanh xem đã hạ hết phanh tay chưa nhé!")
                }
            } else {
                handbrakeDragStartMs = 0L
            }
        }


        // 0D. Cảnh báo sức khỏe ắc quy khi đề nổ (Cranking Voltage < 8.6V — loại bỏ báo giả do sụt áp đề nổ bình thường 8.8–9.6V trên Fadil)
        val crankV = data.crankingMinVoltV
        if (prefs.crankingMonitorEnabled && crankV != null && !crankingWarnedThisTrip && isEngineRunning && data.tripDurationSec >= 6L) {
            crankingWarnedThisTrip = true
            prefs.lastCrankingVoltV = crankV.toFloat()
            if (crankV in 5.5..8.59) {
                val cStr = String.format(Locale.US, "%.1f", crankV).replace(".", " phẩy ")
                if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                activeMessages.add("Ắc quy đề yếu ${String.format(Locale.US, "%.1f", crankV)}V")
                OfflineVietnameseBrain.recordCarHealthSymptom(
                    title = "Tụt huyết áp lúc đề nổ (Ắc quy yếu)",
                    technicalDetail = "Điện áp ắc quy lúc đề nổ vừa tụt xuống $cStr vôn (mức khỏe chuẩn từ 10 phẩy 2 vôn trở lên). ${activeOwnerName()} nên kiểm tra bình DIN45 12V-45Ah, siết lại cọc bình và đo dòng sạc máy phát sớm kẻo khó đề giữa đường ạ."
                )
                if (prefs.simpleBeginnerModeEnabled) {
                    speak("${activeOwnerName()} ơi, bình điện lúc đề máy hơi yếu một chút. Hôm nay xe vẫn đi bình thường, nhưng rảnh nhớ mang ra tiệm kiểm tra bình kẻo hôm sau khó đề nhé!")
                } else {
                    speak("${activeOwnerName()} ơi, lúc vừa đề máy huyết áp em hơi tụt xuống $cStr vôn. Hôm nào rảnh ${activeOwnerName()} cho em đi khám bình ắc quy sớm cho yên tâm nhé!")
                }
            }
        }

        // 0E. Nhắc lịch bảo dưỡng offline theo km OBD2 (dầu máy / dầu CVT) + Đếm ngược Đăng kiểm / Bảo hiểm TNDS
        if ((prefs.maintenanceReminderEnabled || prefs.dateCountdownEnabled) && isEngineRunning && !maintenanceWarnedThisTrip) {
            maintenanceWarnedThisTrip = true
            val reminders = mutableListOf<String>()
            if (prefs.dateCountdownEnabled) {
                DateReminderHelper.buildDueVoiceReminder("đăng kiểm", prefs.inspectionDueDate)?.let { reminders.add(it) }
                DateReminderHelper.buildDueVoiceReminder("bảo hiểm trách nhiệm dân sự", prefs.insuranceDueDate)?.let { reminders.add(it) }
            }
            if (prefs.maintenanceReminderEnabled) {
                val oilDue = prefs.totalOdoKm - prefs.lastOilChangeKm
                val cvtDue = prefs.totalOdoKm - prefs.lastCvtChangeKm
                when {
                    oilDue >= prefs.oilIntervalKm -> {
                        val rem = "${activeOwnerName()} ơi, em đến lịch đi khám định kỳ rồi — em đã chạy quá ${prefs.oilIntervalKm} cây từ lần thay nhớt gần nhất, cho em đi thay nhớt 5W-30 nhé!"
                        reminders.add(rem)
                        OfflineVietnameseBrain.recordCarHealthSymptom(
                            title = "Đến lịch đi khám thay dầu máy",
                            technicalDetail = "Em đã chạy quá mốc ${prefs.oilIntervalKm} km từ lần thay nhớt gần nhất. ${activeOwnerName()} cho em thay nhớt chuẩn 5W-30 đạt tiêu chuẩn Dexos 1 (khoảng 3 phẩy 5 lít, thay cả lọc nhớt là 3 phẩy 7 lít) để máy chạy êm và mát nhất ạ."
                        )
                    }
                    cvtDue >= prefs.cvtIntervalKm -> {
                        val rem = "${activeOwnerName()} ơi, hộp số của em tới lịch khám định kỳ rồi, ${activeOwnerName()} cho em đi kiểm tra và thay dầu hộp số CVT nhé!"
                        reminders.add(rem)
                        OfflineVietnameseBrain.recordCarHealthSymptom(
                            title = "Đến lịch thay dầu hộp số CVT",
                            technicalDetail = "Đã đến mốc bảo dưỡng dầu hộp số CVT Jatco JF015E (mỗi 4 vạn km). ${activeOwnerName()} nhớ thay đúng loại dầu chuẩn CVT (NS-3 hoặc J4) và vệ sinh lọc tinh hộp số để chuyển số mượt ạ."
                        )
                    }
                }
            }
            if (prefs.lastTireCheckMs > 0L) {
                val tireDays = ((now - prefs.lastTireCheckMs) / 86_400_000L).toInt()
                if (tireDays >= 14) {
                    reminders.add("Đã $tireDays ngày chưa kiểm tra áp suất 4 lốp, rảnh ghé bơm chuẩn 2 phẩy 2 cân cho êm xe và đỡ tốn xăng nhé!")
                }
            }
            if (reminders.isNotEmpty()) {
                speak(reminders.joinToString(" "), queueAdd = true)
            }
        }

        // 0E2. Tự kêu đói khi bình xăng thấp (PID 01 2F) + lưu chi tiết kỹ thuật ước lượng số km còn lại
        val fuelPct = data.fuelLevelPct
        if (fuelPct != null && isEngineRunning) {
            val estLiters = (32.0 * fuelPct / 100.0)
            val estKm = (estLiters / 0.062).toInt().coerceAtLeast(5)
            val litersStr = String.format(Locale.US, "%.1f", estLiters).replace(".", " phẩy ")
            when {
                fuelPct <= 8 -> {
                    if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                    activeMessages.add("Đói xăng! Còn $fuelPct%")
                    OfflineVietnameseBrain.recordCarHealthSymptom(
                        title = "Đói xăng khẩn cấp ($fuelPct%)",
                        technicalDetail = "Bình xăng 32 lít của em chỉ còn $fuelPct phần trăm (khoảng $litersStr lít, ước chừng chạy được tầm $estKm cây nữa). Để bình cạn dưới 10 phần trăm dễ làm nóng và giảm tuổi thọ bơm xăng, ${activeOwnerName()} ghé cây xăng gần nhất đổ RON 95 giúp em ngay nhé."
                    )
                    if (!criticalFuelWarnedThisTrip || now - lastLowFuelWarnMs >= 300_000L) {
                        criticalFuelWarnedThisTrip = true
                        lastLowFuelWarnMs = now
                        speak("${activeOwnerName()} ơi em đói lả rồi, bình xăng chỉ còn $fuelPct phần trăm thôi! Mình ghé cây xăng gần nhất cho em uống chút RON 95 ngay kẻo hại bơm xăng ạ!")
                    }
                }
                fuelPct <= 15 -> {
                    activeMessages.add("Sắp hết xăng ($fuelPct%)")
                    OfflineVietnameseBrain.recordCarHealthSymptom(
                        title = "Bắt đầu đói xăng ($fuelPct%)",
                        technicalDetail = "Bình xăng 32 lít của em hiện còn $fuelPct phần trăm (khoảng $litersStr lít, đi thêm được tầm $estKm cây). Tiện đường ${activeOwnerName()} cho em ghé cây xăng nạp RON 95 nhé."
                    )
                    if (now - lastLowFuelWarnMs >= 600_000L) {
                        lastLowFuelWarnMs = now
                        if (prefs.simpleBeginnerModeEnabled) {
                            speak("${activeOwnerName()} ơi, xăng còn đi được khoảng $estKm cây nữa thôi. Xe vẫn chạy bình thường nhưng tiện đường ghé đổ xăng 95 nhé, chạm vào thẻ cảnh báo để em dẫn tới cây xăng gần nhất!")
                        } else {
                            speak("${activeOwnerName()} ơi em hơi đói bụng rồi, xăng chỉ còn $fuelPct phần trăm thôi, ước chừng chạy được tầm $estKm cây nữa. Tiện đường cho em ghé uống chút xăng 95 nhé!")
                        }
                    }
                }
                fuelPct >= 22 -> {
                    criticalFuelWarnedThisTrip = false
                }
            }
        }

        // 0F. Cảnh báo đổ đèo dài ở số D -> nhắc chuyển số L tránh cháy phanh
        if (prefs.downhillAlertEnabled && data.isLongDownhillD) {
            if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
            activeMessages.add("Đổ đèo dài - cân nhắc số L")
            if (now - lastDownhillSpokenMs >= cooldownMs * 2) {
                speak("${activeOwnerName()} ơi mình đang đổ dốc dài đấy, chuyển về số L ghìm máy giúp em để đỡ rà phanh nóng má phanh nhé!")
                lastDownhillSpokenMs = now
            }
        }

        // 1. Nhiệt độ nước làm mát (ECT) + Báo đủ ấm + Tăng nhiệt nhanh dT/dt
        val ect = data.coolantTempC
        if (ect != null) {
            if (ect < 50) startedCold = true
            if (prefs.warmupAlertEnabled && startedCold && !warmupAnnounced && ect >= 65 && isEngineRunning) {
                warmupAnnounced = true
                speak("Máy em ấm ngon rồi ${activeOwnerName()} ơi, giờ đạp ga chạy thoải mái được rồi ạ!", queueAdd = true)
            }

            val warnC = prefs.ectWarnTempC
            val dangerC = prefs.ectDangerTempC
            val hyst = prefs.ectHysteresisC
            val prevState = ectAlertState

            ectAlertState = when {
                ect >= dangerC -> AlertLevel.DANGER
                ect >= warnC -> {
                    if (prevState == AlertLevel.DANGER && ect > dangerC - hyst) AlertLevel.DANGER
                    else AlertLevel.WARNING
                }
                else -> {
                    if (prevState != AlertLevel.NORMAL && ect > warnC - hyst) prevState
                    else AlertLevel.NORMAL
                }
            }

            if (ectAlertState == AlertLevel.DANGER) {
                overallLevel = AlertLevel.DANGER
                activeMessages.add("Nước quá nóng ${ect}°C!")
                if (prevState != AlertLevel.DANGER || now - lastEctSpokenMs >= cooldownMs) {
                    OfflineVietnameseBrain.recordCarHealthSymptom(
                        title = "Sốt cao nguy hiểm — quá nhiệt nước làm mát ($ect°C)",
                        technicalDetail = "Nước làm mát đang lên tới $ect độ C (mức chuẩn 85 đến 98 độ). Cách xử lý ngay: tắt điều hòa AC, bật sưởi cabin nóng hết cỡ để tản nhiệt tạm, tấp lề an toàn cho máy nghỉ và tuyệt đối không mở nắp két nước khi còn nóng. Sau khi nguội hẳn cần kiểm tra mực nước cam Dex-Cool, giắc quạt két nước và van hằng nhiệt ạ."
                    )
                    if (prefs.overheatGuideEnabled && now - lastOverheatGuideMs >= cooldownMs * 2) {
                        speak("${activeOwnerName()} ơi nguy cấp, em sốt cao $ect độ C rồi! Tắt điều hòa, bật sưởi hết cỡ để tản nhiệt tạm rồi tấp lề cho em nghỉ ngay, tuyệt đối đừng mở nắp két nước lúc máy đang nóng nhé!", urgent = true)
                        lastOverheatGuideMs = now
                    } else {
                        speak("${activeOwnerName()} ơi em đang sốt cao $ect độ C, giảm tải rồi tấp lề an toàn cho em hạ nhiệt ngay nhé!", urgent = true)
                    }
                    lastEctSpokenMs = now
                }
            } else if (ectAlertState == AlertLevel.WARNING) {
                if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                activeMessages.add("Nước cao ${ect}°C")
                OfflineVietnameseBrain.recordCarHealthSymptom(
                    title = "Hơi sốt — nước làm mát cao ($ect°C)",
                    technicalDetail = "Nước làm mát đang ở mức $ect độ C (ngưỡng an toàn 85 đến 98 độ). Nếu đang leo dốc dài, ${activeOwnerName()} nới nhẹ chân ga hoặc giảm điều hòa một chút; nếu chạy đường bằng mà vẫn nóng thì nên kiểm tra quạt két nước và mực nước làm mát Dex-Cool ạ."
                )
                if (prevState == AlertLevel.NORMAL || now - lastEctSpokenMs >= cooldownMs) {
                    speak("${activeOwnerName()} ơi em bắt đầu hơi nóng rồi, nước làm mát lên $ect độ C. Chạy nhẹ chân ga một chút và để ý giúp em nhé!")
                    lastEctSpokenMs = now
                }
            } else if (prefs.rapidHeatAlertEnabled && ect >= 93 && data.ectRiseRatePerMin >= 6.0) {
                if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                activeMessages.add("Nhiệt tăng nhanh (${ect}°C)")
                OfflineVietnameseBrain.recordCarHealthSymptom(
                    title = "Nhiệt độ máy tăng nhanh ($ect°C)",
                    technicalDetail = "Nhiệt độ nước làm mát đang tăng tốc nhanh lên $ect độ C (trên 6 độ mỗi phút). Nguyên nhân thường do tải nặng leo dốc, thiếu nước làm mát hoặc quạt két nước chạy yếu ạ."
                )
                if (now - lastRapidHeatSpokenMs >= cooldownMs * 2) {
                    speak("${activeOwnerName()} ơi thân nhiệt em đang tăng khá nhanh, lên $ect độ C rồi, để ý giúp em một chút nhé!")
                    lastRapidHeatSpokenMs = now
                }
            }
        }

        // 1B. Cảnh báo tự động cho PID mở rộng (Nhiệt độ dầu hộp số CVT/AT/DCT, dầu máy, tuổi thọ dầu...)
        val customVal = data.customPidValue
        val customLabel = data.customPidLabel.trim()
        val customUnit = data.customPidUnit.trim()
        if (customVal != null && customLabel.isNotBlank()) {
            val lowerLbl = customLabel.lowercase(Locale.ROOT)
            val isTempPid = customUnit.contains("C", ignoreCase = true) ||
                lowerLbl.contains("nhiệt") || lowerLbl.contains("temp") ||
                lowerLbl.contains("cvt") || lowerLbl.contains("atf") || lowerLbl.contains("dầu số") || lowerLbl.contains("dầu máy")
            val isOilLifePid = (lowerLbl.contains("tuổi thọ") || lowerLbl.contains("oil life")) &&
                (customUnit.contains("%") || lowerLbl.contains("dầu") || lowerLbl.contains("nhớt"))
            if (isTempPid) {
                val valInt = customVal.toInt()
                if (customVal >= 125.0) {
                    overallLevel = AlertLevel.DANGER
                    activeMessages.add("$customLabel quá nóng (${valInt}°C)")
                    OfflineVietnameseBrain.recordCarHealthSymptom(
                        title = "$customLabel quá nóng ($valInt°C)",
                        technicalDetail = "$customLabel đang lên tới $valInt độ C (ngưỡng nguy hiểm từ 125 độ). ${activeOwnerName()} nên giảm ga, tấp vào nơi an toàn để máy nổ không tải cho dầu giải nhiệt, tránh hại hộp số ạ."
                    )
                    if (now - lastCustomPidSpokenMs >= cooldownMs) {
                        speak("Cảnh báo khẩn! $customLabel đang rất nóng, lên tới $valInt độ C rồi. ${activeOwnerName()} giảm ga và cho xe nghỉ giải nhiệt ngay nhé!")
                        lastCustomPidSpokenMs = now
                    }
                } else if (customVal >= 110.0) {
                    if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                    activeMessages.add("$customLabel cao (${valInt}°C)")
                    OfflineVietnameseBrain.recordCarHealthSymptom(
                        title = "$customLabel bắt đầu nóng ($valInt°C)",
                        technicalDetail = "$customLabel đang ở mức $valInt độ C (cảnh báo sớm từ 110 độ). Nếu đang leo dốc hoặc kẹt xe kéo dài, ${activeOwnerName()} chạy êm chân ga để giữ hộp số mát nhé."
                    )
                    if (now - lastCustomPidSpokenMs >= cooldownMs * 2) {
                        speak("${activeOwnerName()} ơi $customLabel bắt đầu hơi nóng, lên $valInt độ C rồi, chạy nhẹ chân ga giúp em nhé!")
                        lastCustomPidSpokenMs = now
                    }
                }
            } else if (isOilLifePid && customVal in 0.0..15.0) {
                val pctInt = customVal.toInt()
                if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                activeMessages.add("$customLabel còn $pctInt%")
                OfflineVietnameseBrain.recordCarHealthSymptom(
                    title = "$customLabel sắp đến hạn ($pctInt%)",
                    technicalDetail = "ECU báo $customLabel chỉ còn $pctInt phần trăm. ${activeOwnerName()} nhớ sắp xếp lịch thay dầu nhớt sớm ạ."
                )
                if (now - lastCustomPidSpokenMs >= cooldownMs * 5) {
                    speak("${activeOwnerName()} ơi $customLabel chỉ còn $pctInt phần trăm thôi, nhớ sắp xếp lịch thay dầu cho em nhé!")
                    lastCustomPidSpokenMs = now
                }
            }
        }

        // 2. Điện áp hệ thống (sạc yếu, quá áp sạc, ắc quy yếu)
        val volt = data.voltageV
        if (volt != null && volt > 5.0) {
            val hystV = prefs.voltHysteresisV.toDouble()
            val voltStr = String.format(Locale.US, "%.1f", volt).replace(".", " phẩy ")

            if (isEngineRunning) {
                voltAccLowActive = false
                val minRun = minOf(prefs.voltRunningMin.toDouble(), 12.2)
                val maxRun = prefs.voltRunningMax.toDouble()

                if (volt > maxRun) {
                    val newlyOver = !voltOverActive
                    voltOverActive = true
                    if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                    activeMessages.add("Quá áp ${String.format(Locale.US, "%.1f", volt)}V")
                    OfflineVietnameseBrain.recordCarHealthSymptom(
                        title = "Quá áp sạc ($voltStr vôn)",
                        technicalDetail = "Điện áp sạc lúc nổ máy đang vọt lên $voltStr vôn (chuẩn 13 phẩy 8 đến 14 phẩy 5 vôn). Khả năng cao bộ tiết chế máy phát đang lỗi, dễ làm phồng ắc quy và hại hộp ECU — ${activeOwnerName()} nên cho em ghé gara điện kiểm tra sớm ạ."
                    )
                    if (newlyOver || now - lastVoltSpokenMs >= cooldownMs) {
                        speak("${activeOwnerName()} ơi điện sạc em đang vọt lên $voltStr vôn hơi cao quá, nghi lỗi tiết chế máy phát rồi, cho em đi khám điện sớm nhé!")
                        lastVoltSpokenMs = now
                    }
                } else if (voltOverActive && volt <= maxRun - hystV) {
                    voltOverActive = false
                }

                // Chờ 12 giây sau khi đề nổ để máy phát ổn định điện áp 14V, tránh báo nhầm sạc yếu lúc vừa đề
                if (data.tripDurationSec >= 12L && volt < minRun) {
                    lowVoltConsecutiveHits++
                    if (lowVoltConsecutiveHits >= 4) {
                        val newlyLow = !voltRunningLowActive
                        voltRunningLowActive = true
                        if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                        activeMessages.add("Sạc yếu ${String.format(Locale.US, "%.1f", volt)}V")
                        OfflineVietnameseBrain.recordCarHealthSymptom(
                            title = "Máy phát sạc yếu ($voltStr vôn)",
                            technicalDetail = "Đang nổ máy nhưng điện áp chỉ còn $voltStr vôn (chuẩn phải 13 phẩy 8 đến 14 phẩy 5 vôn). Nghi ngờ máy phát sạc yếu, dây curoa tổng chùng hoặc lỏng cọc bình — ${activeOwnerName()} tắt bớt phụ tải điện không cần thiết và ghé gara kiểm tra sớm nhé."
                        )
                        if (newlyLow || now - lastVoltSpokenMs >= cooldownMs) {
                            speak("${activeOwnerName()} ơi đang nổ máy mà điện em tụt còn $voltStr vôn thôi, nghi máy phát sạc yếu rồi. Tắt bớt đồ điện không cần thiết và cho em đi khám sớm nhé!")
                            lastVoltSpokenMs = now
                        }
                    }
                } else {
                    lowVoltConsecutiveHits = 0
                    if (voltRunningLowActive && volt >= minRun + hystV) {
                        voltRunningLowActive = false
                    } else if (voltRunningLowActive) {
                        if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                        activeMessages.add("Sạc yếu ${String.format(Locale.US, "%.1f", volt)}V")
                    }
                }
            } else if (rpm != null && rpm == 0) {
                voltRunningLowActive = false
                voltOverActive = false
                val minAcc = minOf(prefs.voltAccMin.toDouble(), 11.2)
                // Bỏ qua nhịp sụt áp đột ngột < 10.2V lúc đang vặn chìa đề nổ và cần 4 nhịp liên tiếp (~6-8s) mới báo bình yếu
                if (volt in 10.2..minAcc) {
                    lowVoltConsecutiveHits++
                    if (lowVoltConsecutiveHits >= 4) {
                        val newlyLow = !voltAccLowActive
                        voltAccLowActive = true
                        if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                        activeMessages.add("Bình yếu ${String.format(Locale.US, "%.1f", volt)}V")
                        OfflineVietnameseBrain.recordCarHealthSymptom(
                            title = "Ắc quy yếu khi chờ ACC ($voltStr vôn)",
                            technicalDetail = "Điện áp bình DIN45 lúc tắt máy chỉ còn $voltStr vôn (dưới ngưỡng khỏe 12 phẩy 4 vôn). ${activeOwnerName()} nên nổ máy sớm để nạp lại điện, đừng bật màn hình hay đèn lâu kẻo hết bình không đề được ạ."
                        )
                        if (newlyLow || now - lastVoltSpokenMs >= cooldownMs) {
                            speak("${activeOwnerName()} ơi bình điện em hơi yếu rồi, chỉ còn $voltStr vôn thôi. Đừng mở điện lâu kẻo lát nữa em không đề nổi nhé!")
                            lastVoltSpokenMs = now
                        }
                    }
                } else {
                    lowVoltConsecutiveHits = 0
                    if (voltAccLowActive && volt >= minAcc + hystV) {
                        voltAccLowActive = false
                    } else if (voltAccLowActive) {
                        if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                        activeMessages.add("Bình yếu ${String.format(Locale.US, "%.1f", volt)}V")
                    }
                }
            }
        }

        // 3. Cảnh báo vòng tua cao kéo dài (không báo nhầm "nới ga" khi đang về số L ghìm máy đổ đèo)
        val highRpmLimit = prefs.highRpmAlertThreshold
        val slopeForRpm = data.slopePct ?: 0.0
        val thrForRpm = data.throttlePct ?: 0.0
        val isEngineBrakingDownhill = slopeForRpm <= -3.5 && thrForRpm <= 15.0 && (rpm ?: 0) < 5500
        if (prefs.highRpmAlertEnabled && rpm != null && highRpmLimit >= 3500 && rpm >= highRpmLimit && !isEngineBrakingDownhill) {
            highRpmHits++
            if (highRpmHits >= 5) {
                if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                activeMessages.add("Vòng tua cao $rpm")
                if (now - lastHighRpmSpokenMs >= cooldownMs) {
                    speak("${activeOwnerName()} ơi vòng tua em đang kéo hơi cao, tận $rpm vòng một phút đấy, nới nhẹ ga cho êm máy nhé!")
                    lastHighRpmSpokenMs = now
                }
            }
        } else {
            highRpmHits = 0
        }

        // 3B. Cảnh báo vượt tốc độ cài đặt (hoạt động cả OBD2 lẫn GPS đầu OXPRO)
        val liveSpd = data.speedKmh
        val spdLimit = prefs.overspeedLimitKmh
        if (prefs.overspeedAlertEnabled && liveSpd != null && spdLimit >= 30) {
            if (liveSpd >= spdLimit) {
                overspeedHits++
                if (overspeedHits >= 3) {
                    val newlyOver = !overspeedActive
                    overspeedActive = true
                    if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                    activeMessages.add("Quá tốc độ $liveSpd/$spdLimit km/h")
                    if (newlyOver || now - lastOverspeedSpokenMs >= maxOf(cooldownMs, 60_000L)) {
                        speak("${activeOwnerName()} ơi tốc độ đang là $liveSpd cây một giờ, vượt mức $spdLimit rồi — mình nới nhẹ chân ga cho an toàn nhé!")
                        lastOverspeedSpokenMs = now
                    }
                }
            } else if (liveSpd <= spdLimit - 5) {
                overspeedHits = 0
                overspeedActive = false
            }
        } else {
            overspeedHits = 0
            overspeedActive = false
        }

        // 4. Chẩn đoán sớm quạt két nước / giắc quạt lỏng (đặc thù Fadil) & van hằng nhiệt
        if (prefs.fanThermostatWatchEnabled && ect != null && isEngineRunning) {
            if (speed < 15 && ect >= 102) {
                if (fanFailStartMs == 0L || ect < lastFanTempC) {
                    fanFailStartMs = now
                    lastFanTempC = ect
                } else if (now - fanFailStartMs >= 25_000L && now - lastFanWarnMs >= cooldownMs * 2) {
                    overallLevel = AlertLevel.DANGER
                    activeMessages.add("Nghi lỗi quạt két nước!")
                    OfflineVietnameseBrain.recordCarHealthSymptom(
                        title = "Nghi lỗi quạt két nước ($ect°C)",
                        technicalDetail = "Xe chạy chậm dưới 15 cây một giờ mà nước làm mát cứ tăng qua 102 độ không chịu hạ. Bệnh hay gặp trên Fadil là lỏng giắc quạt két nước, cháy rơ-le hoặc yếu mô-tơ quạt — ${activeOwnerName()} tấp lề mở capo kiểm tra xem quạt có quay không nhé."
                    )
                    speak("${activeOwnerName()} ơi mình đi chậm mà thân nhiệt em cứ tăng qua 102 độ không hạ, nghi quạt két nước không quay hoặc lỏng giắc rồi! Kiểm tra giúp em sớm nhé!", urgent = true)
                    lastFanWarnMs = now
                }
            } else {
                fanFailStartMs = 0L
            }

            // Chỉ chẩn đoán kẹt mở van hằng nhiệt khi XE ĐANG CHẠY (>= 30 km/h) đủ >= 15 phút (tránh báo nhầm khi nổ đứng im bật quạt gió/sưởi mùa đông!)
            if (!thermostatWarnedThisTrip && speed >= 30 && data.tripDurationSec >= 900L && ect in 20..68) {
                thermostatWarnedThisTrip = true
                activeMessages.add("Nghi kẹt mở van hằng nhiệt")
                OfflineVietnameseBrain.recordCarHealthSymptom(
                    title = "Nghi kẹt mở van hằng nhiệt ($ect°C)",
                    technicalDetail = "Xe đã chạy hơn 15 phút ở tốc độ đều mà nước làm mát vẫn chỉ $ect độ C (dưới 69 độ). Có thể van hằng nhiệt bị kẹt mở khiến máy lâu đạt nhiệt chuẩn và tốn xăng hơn — hôm nào tiện ${activeOwnerName()} cho gara kiểm tra van hằng nhiệt nhé."
                )
                speak("${activeOwnerName()} ơi mình chạy hơn 15 phút rồi mà nước làm mát vẫn chỉ $ect độ, nghi van hằng nhiệt bị kẹt mở rồi. Hôm nào rảnh cho em đi kiểm tra cho đỡ tốn xăng nhé!")
            }
        }

        // 5. Cảnh báo sớm nguy cơ tải nhiệt cao / ECU sắp cắt điều hòa khi leo đèo
        if (prefs.acCutoffEarlyWarnEnabled && ect != null && (data.engineLoadPct ?: 0.0) >= 80.0 && ect >= 97 && data.ectRiseRatePerMin >= 3.5) {
            if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
            activeMessages.add("Tải nhiệt đèo cao (${ect}°C)")
            OfflineVietnameseBrain.recordCarHealthSymptom(
                title = "Tải nhiệt cao khi leo dốc ($ect°C)",
                technicalDetail = "Động cơ đang kéo tải trên 80 phần trăm, nước làm mát $ect độ và tăng nhanh. Nếu tiếp tục căng tải, ECU có thể tự ngắt lốc điều hòa để bảo vệ máy — ${activeOwnerName()} giảm nhẹ điều hòa hoặc tăng nhiệt độ cabin chút để em leo dốc khỏe hơn nhé."
            )
            if (now - lastAcWarnMs >= cooldownMs * 2) {
                speak("${activeOwnerName()} ơi leo dốc này hơi nặng đô, máy em lên $ect độ rồi. Giảm nhẹ điều hòa một chút giúp em thở cho khỏe nhé!")
                lastAcWarnMs = now
            }
        }

        // 6. Phân tích Fuel Trim (STFT + LTFT) phát hiện sớm rò khí nạp / cảm biến MAF-MAP / nhiên liệu kém
        val stft = data.stftPct
        val ltft = data.ltftPct
        if (prefs.fuelTrimWatchEnabled && stft != null && ltft != null && rpm in 1200..3500 && (data.engineLoadPct ?: 0.0) in 20.0..70.0) {
            val totalTrim = stft + ltft
            if (kotlin.math.abs(totalTrim) >= 15.0) {
                fuelTrimAbnormalHits++
                if (fuelTrimAbnormalHits >= 12) {
                    if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                    activeMessages.add("Lệch Fuel Trim ${String.format(Locale.US, "%+.0f%%", totalTrim)}")
                    val stateVi = if (totalTrim > 0) "nghèo xăng hoặc hở ống gió nạp" else "thừa xăng"
                    val trimStr = String.format(Locale.US, "%+.0f", totalTrim)
                    OfflineVietnameseBrain.recordCarHealthSymptom(
                        title = "Lệch hòa khí Fuel Trim ($trimStr%)",
                        technicalDetail = "Tổng chỉ số hòa khí STFT cộng LTFT đang lệch $trimStr phần trăm (chuẩn trong khoảng cộng trừ 10 phần trăm), nghi ngờ $stateVi. Hôm nào về gara ${activeOwnerName()} nhớ bảo thợ kiểm tra lọc gió, ống gió nạp, cảm biến oxy và vệ sinh họng ga, kim phun cho em nhé."
                    )
                    if (now - lastFuelTrimWarnMs >= cooldownMs * 4) {
                        speak("${activeOwnerName()} ơi em thấy bụng hơi khó tiêu, chỉ số hòa khí lệch $trimStr phần trăm nghi $stateVi. Hôm nào rảnh cho em ghé gara kiểm tra lọc gió với kim phun nhé!")
                        lastFuelTrimWarnMs = now
                    }
                }
            } else {
                fuelTrimAbnormalHits = 0
            }
        }

        // 6B. Giám sát nhiệt độ dầu máy trực tiếp từ ECU GM/Fadil (PID 22005C, A-40 °C) — cảnh báo 2 tầng quá nhiệt
        val liveOilTemp = data.oilTempC
        if (isEngineRunning && liveOilTemp != null) {
            val oilInt = liveOilTemp.toInt()
            if (liveOilTemp >= 130.0) {
                overallLevel = AlertLevel.DANGER
                activeMessages.add("Dầu máy quá nhiệt ${oilInt}°C")
                if (now - lastOilTempWarnMs >= 90_000L) {
                    lastOilTempWarnMs = now
                    OfflineVietnameseBrain.recordCarHealthSymptom(
                        title = "Dầu máy quá nhiệt (${oilInt}°C)",
                        technicalDetail = "Nhiệt độ dầu động cơ đọc từ ECU (PID 22005C) đã lên ${oilInt} độ. ${activeOwnerName()} nên giảm tốc, tấp lề an toàn để máy chạy không tải hạ nhiệt và kiểm tra mức nhớt, nước làm mát ngay ạ."
                    )
                    speak("Cảnh báo khẩn! Nhiệt độ dầu máy đã vọt lên $oilInt độ rồi, ${activeOwnerName()} giảm ga tấp lề an toàn cho máy nghỉ và kiểm tra nhớt ngay nhé!")
                }
            } else if (liveOilTemp >= 120.0) {
                if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                activeMessages.add("Dầu máy nóng ${oilInt}°C")
                if (now - lastOilTempWarnMs >= 3 * 60_000L) {
                    lastOilTempWarnMs = now
                    speak("${activeOwnerName()} ơi nhiệt độ dầu máy đang hơi cao ở mức $oilInt độ, mình giảm nhẹ chân ga hoặc tắt bớt điều hòa lúc leo dốc cho máy mát nhé!")
                }
            }
        }

        // 6C. Giám sát áp suất gas điều hòa A/C từ ECU GM/Fadil (PID 221144) khi đang nổ máy
        val acKpa = data.acPressureKpa
        if (acKpa != null && isEngineRunning) {
            if (acKpa < 180.0) {
                acPressureLowHits++
                acPressureHighHits = 0
                if (acPressureLowHits >= 3) {
                    if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                    val kpaInt = acKpa.toInt()
                    activeMessages.add("Gas A/C thấp (${kpaInt} kPa)")
                    OfflineVietnameseBrain.recordCarHealthSymptom(
                        title = "Áp suất gas điều hòa thấp ($kpaInt kPa)",
                        technicalDetail = "Áp suất gas A/C đang xuống thấp chỉ còn $kpaInt kPa (bình thường tắt A/C khoảng 400 đến 600 kPa, bật A/C khoảng 1000 đến 1700 kPa). Nghi thiếu gas hoặc rò rỉ giàn lạnh — kiểm tra sớm tránh hại lốc điều hòa ạ."
                    )
                    if (now - lastAcPressWarnMs >= maxOf(cooldownMs * 3, 180_000L)) {
                        speak("${activeOwnerName()} ơi áp suất gas điều hòa tụt thấp còn $kpaInt kPa, nghi hụt gas rồi — kiểm tra sớm cho mát sâu và đỡ hại lốc nhé!")
                        lastAcPressWarnMs = now
                    }
                }
            } else if (acKpa >= 2400.0) {
                acPressureHighHits++
                acPressureLowHits = 0
                if (acPressureHighHits >= 2) {
                    if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                    val kpaInt = acKpa.toInt()
                    activeMessages.add("Gas A/C quá áp (${kpaInt} kPa)")
                    OfflineVietnameseBrain.recordCarHealthSymptom(
                        title = "Áp suất gas điều hòa quá cao ($kpaInt kPa)",
                        technicalDetail = "Áp suất gas A/C vọt lên $kpaInt kPa (ngưỡng an toàn dưới 2200 kPa). Nghi quạt giàn nóng quay yếu, giàn nóng bẩn hoặc nạp dư gas — nên giảm điều hòa và kiểm tra sớm ạ."
                    )
                    if (now - lastAcPressWarnMs >= maxOf(cooldownMs * 3, 180_000L)) {
                        speak("${activeOwnerName()} ơi áp suất gas điều hòa đang lên rất cao $kpaInt kPa, nên giảm điều hòa và kiểm tra quạt giàn nóng sớm nhé!")
                        lastAcPressWarnMs = now
                    }
                }
            } else {
                acPressureLowHits = 0
                acPressureHighHits = 0
            }
        }

        // 6D. Nhắc giữ ga nhẹ khi máy & dầu CVT còn nguội lúc mới khởi hành (< 45°C mà kéo tua >= 2600)
        if (!coldRevWarnedThisTrip && ect != null && ect in 1..45 && isEngineRunning && data.tripDurationSec <= 120L && (rpm ?: 0) >= 2600) {
            coldRevWarnedThisTrip = true
            speak("${activeOwnerName()} ơi máy và dầu hộp số mới nổ còn nguội $ect độ, mình đệm ga êm nhẹ một hai phút đầu cho dầu bôi trơn đều rồi hẵng thốc ga nhé!")
        }

        // 6E. Nhắc về số L ghìm máy khi đổ đèo dốc dài (>= 5.5% xuống dốc liên tục >= 10 giây ở tốc độ >= 35 km/h)
        if (slopeForRpm <= -5.5 && (liveSpd ?: 0) >= 35) {
            if (longDownhillLStartMs == 0L) longDownhillLStartMs = now
            else if (now - longDownhillLStartMs >= 10_000L && now - lastDownhillRemindMs >= 15 * 60_000L) {
                lastDownhillRemindMs = now
                speak("${activeOwnerName()} ơi đang xuống dốc dài, nhớ gạt cần số về L để ghìm máy bằng động cơ và nhấp phanh dứt khoát cho đỡ nóng phanh nhé!")
            }
        } else {
            longDownhillLStartMs = 0L
        }

        // 6F. Cảnh báo quá nhiệt dầu hộp số CVT (đặc trị Fadil CVT7 JF015E khi leo đèo dài)
        val cVal = data.customPidValue
        val isCvtPid = data.customPidLabel.contains("CVT", ignoreCase = true) ||
            data.customPidLabel.contains("hộp số", ignoreCase = true) ||
            data.customPidLabel.contains("dầu số", ignoreCase = true)
        if (isCvtPid && cVal != null && isEngineRunning) {
            val cvtC = cVal.toInt()
            if (cvtC >= 115) {
                overallLevel = AlertLevel.DANGER
                activeMessages.add("Dầu CVT quá nóng ${cvtC}°C!")
                OfflineVietnameseBrain.recordCarHealthSymptom(
                    title = "Quá nhiệt dầu hộp số CVT ($cvtC°C)",
                    technicalDetail = "Nhiệt độ dầu hộp số CVT đã lên tới $cvtC độ C (ngưỡng nguy hiểm từ 115 độ). ${activeOwnerName()} nên tấp lề an toàn, về số P hoặc N nổ cầm chừng cho két làm mát hạ nhiệt xuống dưới 95 độ rồi hẵng chạy tiếp để bảo vệ dây đai CVT ạ."
                )
                if (now - lastCvtHotWarnMs >= maxOf(cooldownMs, 45_000L)) {
                    speak("${activeOwnerName()} ơi dầu hộp số CVT đang quá nóng $cvtC độ rồi! Tấp lề an toàn về P nổ cầm chừng cho hạ nhiệt ngay để bảo vệ hộp số nhé!", urgent = true)
                    lastCvtHotWarnMs = now
                }
            } else if (cvtC >= 105) {
                if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                activeMessages.add("Dầu CVT nóng ${cvtC}°C")
                if (now - lastCvtHotWarnMs >= maxOf(cooldownMs * 2, 120_000L)) {
                    speak("${activeOwnerName()} ơi dầu hộp số CVT đang nóng lên $cvtC độ rồi, mình dịu ga lại hoặc về số L nếu đang leo dốc cho đỡ hại hộp số nhé!")
                    lastCvtHotWarnMs = now
                }
            }
        }

        // 6G. Cảnh báo sắp hết xăng (PID 012F) + lưu đề xuất để chủ xe nói "Ừ tìm đi" là mở dẫn đường cây xăng ngay
        val reserveFuelPct = data.fuelLevelPct
        if (reserveFuelPct != null && reserveFuelPct in 1..100 && isEngineRunning && data.tripDurationSec >= 20L) {
            val estKm = ((reserveFuelPct / 100.0) * 32.0 / 0.072).toInt().coerceAtLeast(5)
            if (reserveFuelPct <= 8) {
                if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                activeMessages.add("Sắp cạn xăng (${reserveFuelPct}% ~${estKm}km)")
                if (!fuelCriticalWarnedThisTrip) {
                    fuelCriticalWarnedThisTrip = true
                    fuelLowWarnedThisTrip = true
                    val msg = "${activeOwnerName()} ơi bình xăng chỉ còn $reserveFuelPct phần trăm, đi được tầm $estKm cây nữa thôi! Anh có muốn em tìm cây xăng gần nhất không?"
                    OfflineVietnameseBrain.recordProactiveAssistantTurn(msg)
                    speak(msg, urgent = true)
                }
            } else if (reserveFuelPct <= 15 && !fuelLowWarnedThisTrip) {
                fuelLowWarnedThisTrip = true
                val msg = "${activeOwnerName()} ơi xăng còn khoảng $reserveFuelPct phần trăm, chạy được tầm $estKm cây nữa. Anh có muốn em tìm cây xăng gần đây đổ sớm không?"
                OfflineVietnameseBrain.recordProactiveAssistantTurn(msg)
                speak(msg)
            }
        }

        // 6H. Báo nhẹ khi máy từ nguội (< 48°C) đã ấm đều lên nhiệt độ vận hành (>= 75°C)
        if (ect != null && isEngineRunning) {
            if (ect in 1..48 && data.tripDurationSec <= 180L) {
                startedColdThisTrip = true
            } else if (startedColdThisTrip && !warmupReadySpokenThisTrip && ect >= 75 && data.tripDurationSec <= 900L) {
                warmupReadySpokenThisTrip = true
                speak("Máy và dầu đã ấm đều $ect độ rồi, ${activeOwnerName()} chạy thoải mái nhé!")
            }
        }

        // 6I. Cảnh báo khí nạp quá nóng (Heat-Soak >= 58°C khi tải cao)
        val iat = data.intakeTempC
        if (iat != null && iat >= 58 && isEngineRunning && (data.engineLoadPct ?: 0.0) >= 65.0) {
            if (now - lastHighIatWarnMs >= 10 * 60_000L) {
                lastHighIatWarnMs = now
                speak("${activeOwnerName()} ơi khí nạp khoang máy đang khá nóng $iat độ, máy sẽ hơi ì hơn bình thường một chút nhé!")
            }
        }

        // 6J. Giám sát quạt két nước ECU (PID 2211A1): nước >= 102°C nhưng lệnh quạt vẫn 0%
        val fanCmdPct = data.coolingFanPct
        if (isEngineRunning && ect != null && ect >= 102 && fanCmdPct != null && fanCmdPct < 5.0 && !coolingFanWarnedThisTrip) {
            coolingFanWarnedThisTrip = true
            if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
            activeMessages.add("Quạt két nước 0% (${ect}°C)")
            speak("${activeOwnerName()} chú ý nhé, nước làm mát đã lên $ect độ nhưng lệnh quạt két nước vẫn bằng không, nên kiểm tra rơ le hoặc cầu chì quạt sớm ạ!")
        }

        // 6K. Giám sát nhiệt bầu xúc tác khí thải (PID 013C >= 880°C)
        val catTempVal = data.catalystTempC
        if (isEngineRunning && catTempVal != null && catTempVal >= 880.0 && !catalystHotWarnedThisTrip) {
            catalystHotWarnedThisTrip = true
            if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
            activeMessages.add("Bầu xúc tác nóng ${catTempVal.toInt()}°C")
            speak("${activeOwnerName()} ơi bầu xúc tác khí thải đang rất nóng ${catTempVal.toInt()} độ, mình giảm nhẹ chân ga cho máy đỡ quá tải nhé!")
        }

        // 6L. Giám sát bỏ máy 4 xi-lanh trực tiếp (PID 2211EA..ED >= 5 lần khi nổ máy)
        val misfireCnt = data.misfireCylTotal
        if (isEngineRunning && misfireCnt != null && misfireCnt >= 5 && !misfireWarnedThisTrip) {
            misfireWarnedThisTrip = true
            if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
            activeMessages.add("Bỏ máy $misfireCnt lần")
            speak("${activeOwnerName()} ơi ECU vừa ghi nhận hiện tượng bỏ máy $misfireCnt lần, hôm nào tiện mình kiểm tra bugi hoặc bô bin đánh lửa nhé!")
        }

        // 6M. Cảnh báo góc đánh lửa tụt sâu (nghi xăng kém / kích nổ — PID 010E)
        val timingDeg = data.timingAdvanceDeg
        if (isEngineRunning && (rpm ?: 0) >= 1500 && (data.engineLoadPct ?: 0.0) >= 50.0 && timingDeg != null && timingDeg <= -6.0) {
            if (now - lastTimingKnockWarnMs >= 5 * 60_000L) {
                lastTimingKnockWarnMs = now
                if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                activeMessages.add("Đánh lửa trễ ${String.format(Locale.US, "%.0f°", timingDeg)}")
                speak("${activeOwnerName()} ơi góc đánh lửa đang bị tụt sâu khi đạp ga, có thể xăng vừa đổ chưa chuẩn hoặc máy hơi kích nổ nhé!")
            }
        }

        // 6N. Cảnh báo cảm biến Oxy trước bầu lọc (PID 0114) bất thường khi máy đã nóng ổn định
        val o2Front = data.o2B1S1Volts
        if (isEngineRunning && (ect ?: 0) >= 75 && data.tripDurationSec >= 180L && o2Front != null && (o2Front < 0.03 || o2Front > 1.15) && !o2SensorWarnedThisTrip) {
            o2SensorWarnedThisTrip = true
            if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
            activeMessages.add("Cảm biến Oxy B1S1 bất thường")
            speak("${activeOwnerName()} ơi tín hiệu cảm biến Oxy trước bầu lọc đang báo lệch chuẩn, nếu thấy xe hơi hao xăng thì hôm nào tiện kiểm tra nhé!")
        }

        // 6O. Nhắc lịch sử bỏ máy 4 xi-lanh lúc khởi động (PID 221201..04)
        val misfireHist = data.misfireHistoryTotal
        if (isEngineRunning && data.tripDurationSec >= 30L && misfireHist != null && misfireHist >= 10 && !misfireHistoryWarnedThisTrip) {
            misfireHistoryWarnedThisTrip = true
            speak("${activeOwnerName()} ơi trong lịch sử ECU có lưu $misfireHist lần bỏ máy trước đây, kỳ bảo dưỡng tới mình nhớ kiểm tra bugi và bô bin nhé!")
        }

        // 6P. Cảnh báo cảm biến gõ máy Knock (PID 2211A6 >= 3.5V khi tải cao) — bắt sớm xăng kém / kích nổ
        val knockV = data.knockVolts
        if (isEngineRunning && (data.engineLoadPct ?: 0.0) >= 45.0 && knockV != null) {
            if (knockV >= 3.5) {
                knockHighHits++
                if (knockHighHits >= 2 && now - lastKnockSensorWarnMs >= 5 * 60_000L) {
                    lastKnockSensorWarnMs = now
                    if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                    activeMessages.add("Gõ máy Knock ${String.format(Locale.US, "%.1fV", knockV)}")
                    OfflineVietnameseBrain.recordCarHealthSymptom(
                        title = "Cảm biến gõ máy Knock cao (${String.format(Locale.US, "%.2fV", knockV)})",
                        technicalDetail = "Cảm biến gõ máy (2211A6) tăng vọt khi tải cao, dấu hiệu kích nổ do xăng kém hoặc muội buồng đốt. Nên ưu tiên đổ xăng RON 95-III uy tín."
                    )
                    speak("${activeOwnerName()} ơi cảm biến gõ máy vừa báo cao khi đạp ga, có dấu hiệu kích nổ nhẹ — lần đổ xăng tới mình ưu tiên xăng RON 95 cây uy tín nhé!")
                }
            } else {
                knockHighHits = 0
            }
        }

        // 6Q. Giám sát hở cổ hút MAP (010B) & lỗi cảm biến gió MAF (0110)
        val mapVal = data.mapKpa
        val isHotIdleNoAc = isEngineRunning && (rpm ?: 0) in 600..1050 && speed == 0 && (ect ?: 0) >= 75 &&
            data.tripDurationSec >= 180L && ((data.acPressureKpa ?: 0.0) < 900.0)
        if (isHotIdleNoAc && mapVal != null && !mapLeakWarnedThisTrip) {
            if (mapVal >= 54) {
                mapIdleHighHits++
                if (mapIdleHighHits >= 4) {
                    mapLeakWarnedThisTrip = true
                    if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                    activeMessages.add("MAP không tải cao (${mapVal} kPa)")
                    OfflineVietnameseBrain.recordCarHealthSymptom(
                        title = "Áp suất cổ hút MAP không tải cao ($mapVal kPa)",
                        technicalDetail = "Khi nổ không tải ấm máy, MAP chuẩn Fadil khoảng 28 đến 42 kPa. Lên $mapVal kPa có thể bị hở ống chân không cổ hút hoặc bẩn họng ga."
                    )
                    speak("${activeOwnerName()} ơi áp suất cổ hút lúc nổ không tải đang hơi cao $mapVal kPa, hôm nào tiện mình kiểm tra ống gió cổ hút hoặc vệ sinh họng ga nhé!")
                }
            } else {
                mapIdleHighHits = 0
            }
        }
        val mafVal = data.mafGramsPerSec
        if (isEngineRunning && (rpm ?: 0) >= 650 && data.tripDurationSec >= 60L && mafVal != null && !mafWarnedThisTrip) {
            if (mafVal <= 0.15) {
                mafZeroHits++
                if (mafZeroHits >= 4) {
                    mafWarnedThisTrip = true
                    if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                    activeMessages.add("Cảm biến MAF bất thường (0 g/s)")
                    speak("${activeOwnerName()} chú ý nhé, máy đang nổ nhưng cảm biến lưu lượng gió MAF lại báo bằng không, nên kiểm tra lại giắc cắm cảm biến gió sớm ạ!")
                }
            } else {
                mafZeroHits = 0
            }
        }

        // 6R. So sánh cặp cảm biến Oxy S2 (0115) phát hiện bầu xúc tác yếu sớm (trước lỗi P0420)
        val o2Rear = data.o2B1S2Volts
        if (isEngineRunning && (ect ?: 0) >= 80 && speed >= 25 && data.tripDurationSec >= 300L && o2Rear != null && !catEfficiencyWarnedThisTrip) {
            if (o2Rear < o2S2MinCruise) o2S2MinCruise = o2Rear
            if (o2Rear > o2S2MaxCruise) o2S2MaxCruise = o2Rear
            o2S2CruiseSamples++
            if (o2S2CruiseSamples >= 10 && (o2S2MaxCruise - o2S2MinCruise) >= 0.55) {
                catEfficiencyWarnedThisTrip = true
                if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                activeMessages.add("Oxy S2 dao động mạnh (bầu xúc tác)")
                OfflineVietnameseBrain.recordCarHealthSymptom(
                    title = "Cảm biến Oxy S2 sau bầu lọc dao động mạnh",
                    technicalDetail = "Tín hiệu Oxy B1S2 (0115) dao động biên độ lớn khi chạy đều ấm máy, dấu hiệu bầu xúc tác khí thải đang giảm hiệu quả lọc (dễ sinh lỗi P0420)."
                )
                speak("${activeOwnerName()} ơi cảm biến Oxy sau bầu lọc đang dao động hơi mạnh, dấu hiệu bầu xúc tác bắt đầu giảm hiệu quả — kỳ bảo dưỡng tới mình nhớ kiểm tra nhé!")
            }
        }

        // 6S. Nhắc nhẹ nếu ECU vừa bị xóa lỗi / tháo cọc bình (0131 & 0130) + kiểm tra van EVAP (012E)
        val distClr = data.distSinceClearKm
        val wuClr = data.warmupsSinceClear
        if (isEngineRunning && data.tripDurationSec >= 30L && !clearResetNotifiedThisTrip && distClr != null && distClr in 0..5 && (wuClr == null || wuClr <= 1)) {
            clearResetNotifiedThisTrip = true
            speak("Em ghi nhận ECU vừa mới được xóa lỗi hoặc tháo cọc bình gần đây, quãng đường theo dõi sau xóa lỗi hiện là $distClr cây nhé ${activeOwnerName()}!")
        }
        val evapPct = data.evapPurgePct
        if (isEngineRunning && (ect ?: 0) >= 80 && speed >= 40 && data.tripDurationSec >= 600L && evapPct != null && !evapWarnedThisTrip) {
            if (evapPct <= 0.5) {
                evapStuckZeroSamples++
                if (evapStuckZeroSamples >= 20) {
                    evapWarnedThisTrip = true
                    speak("${activeOwnerName()} ơi xe chạy đều máy đã ấm lâu nhưng van hồi hơi xăng EVAP vẫn đứng ở mức không phần trăm, nếu thấy có mùi xăng sống thì mình kiểm tra van EVAP nhé!")
                }
            } else {
                evapStuckZeroSamples = 0
            }
        }

        // 6T. Phát hiện họng ga bẩn (trên Fadil 1.4L, PID 0111 không tải kèm quạt gió/tải điện thường 18-28% -> chỉ nhắc khi >= 32% liên tục 12 mẫu lúc máy ấm >= 85°C)
        val tpsVal = data.throttlePct
        if (isHotIdleNoAc && (ect ?: 0) >= 85 && data.tripDurationSec >= 300L && tpsVal != null && !tpsDirtyWarnedThisTrip) {
            if (tpsVal >= 32.0) {
                tpsIdleHighHits++
                if (tpsIdleHighHits >= 12) {
                    tpsDirtyWarnedThisTrip = true
                    speak("${activeOwnerName()} ơi độ mở bướm ga lúc nổ không tải đang khá cao ${tpsVal.toInt()} phần trăm, kỳ bảo dưỡng tới mình vệ sinh họng ga cho máy êm và đỡ hao xăng nhé!")
                }
            } else {
                tpsIdleHighHits = 0
            }
        }

        // 6U. Phát hiện máy làm nóng quá chậm (chỉ kiểm tra khi xe đang chạy >= 30 km/h sau >= 15 phút mà nước vẫn <= 62°C)
        if (isEngineRunning && data.tripDurationSec >= 900L && speed >= 30 && ect != null && ect in 1..62 && !slowWarmupWarnedThisTrip) {
            slowWarmupWarnedThisTrip = true
            if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
            activeMessages.add("Máy làm nóng chậm (${ect}°C)")
            OfflineVietnameseBrain.recordCarHealthSymptom(
                title = "Động cơ làm nóng quá chậm ($ect°C sau 15 phút)",
                technicalDetail = "Sau hơn 15 phút chạy tốc độ đều mà nước làm mát vẫn chỉ $ect độ C (chuẩn 85–98°C), nghi van hằng nhiệt bị kẹt mở khiến máy tốn xăng hơn bình thường."
            )
            speak("${activeOwnerName()} ơi xe chạy hơn 15 phút rồi mà nước làm mát vẫn chỉ $ect độ, có thể van hằng nhiệt bị kẹt mở làm hơi hao xăng đấy — hôm nào tiện mình kiểm tra nhé!")
        }

        // 7. Nhắc nghỉ ngơi lái đường dài (ban đêm 22h-5h nhắc sau 90 phút, ban ngày sau 2 giờ - chạy cả khi chưa cắm OBD2)
        val curHour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val fatigueThresholdSec = if (curHour >= 22 || curHour < 5) 5400L else 7200L
        if (prefs.fatigueReminderEnabled && data.tripDurationSec >= fatigueThresholdSec && speed >= 10 && now - lastFatigueWarnMs >= 30 * 60_000L) {
            lastFatigueWarnMs = now
            val mins = data.tripDurationSec / 60L
            speak("${activeOwnerName()} ơi mình chạy liên tục $mins phút rồi đấy! Tiện trạm nghỉ tấp vào vươn vai uống ngụm nước mấy phút cho tỉnh táo, em cũng được thở chút nhé!")
        }

        // 8. Nhắc giải nhiệt trước khi tắt máy sau khi vừa leo dốc nóng (Cooldown Assist)
        if (prefs.cooldownAssistEnabled && data.needsCooldownAssist) {
            if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
            val ectNow = data.coolantTempC ?: 96
            activeMessages.add("Chờ hạ nhiệt 30-60s (${ectNow}°C)")
            if (now - lastCooldownAssistMs >= 180_000L) {
                speak("${activeOwnerName()} ơi em vừa leo tải hơi nóng $ectNow độ, để em nổ cầm chừng tầm 30 đến 60 giây cho quạt hạ nhiệt rồi hẵng tắt máy nhé!")
                lastCooldownAssistMs = now
            }
        }

        // 9. Cảnh báo nổ máy đứng yên quá lâu (không mâu thuẫn với giải nhiệt leo dốc, nới gấp đôi khi nắng gắt >= 36°C)
        val baseIdleLimitSec = prefs.idlingAlertMinutes * 60L
        val effectiveIdleLimitSec = if ((data.ambientTempC ?: 0) >= 36) baseIdleLimitSec * 2L else baseIdleLimitSec
        if (prefs.idlingAlertEnabled && !data.needsCooldownAssist && data.idlingDurationSec >= effectiveIdleLimitSec) {
            val idleMins = data.idlingDurationSec / 60L
            if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
            activeMessages.add("Nổ máy chờ ${idleMins} phút")
            if (now - lastIdlingAlertMs >= 300_000L) {
                speak("${activeOwnerName()} ơi mình nổ máy đứng yên hơn $idleMins phút rồi đó, nếu còn chờ lâu thì tắt máy cho em nghỉ đỡ tốn xăng nha!")
                lastIdlingAlertMs = now
            }
        }

        // 10. Nhắc bật đèn chiếu sáng thông minh cho Fadil 2019 (đọc tín hiệu đèn thật MAIN[4] từ OXPRO Canbus: đã bật đèn thì không nhắc nữa!)
        val canHeadlightsOn = com.fadil.obdhud.obd.FytSyuCanbusBridge.getFreshHeadlightsOn()
        if (prefs.headlightReminderEnabled && !headlightRemindedThisTrip && (liveSpd ?: 0) >= 15 && canHeadlightsOn != true) {
            val poorVis = OnlineQuickLookupEngine.getPoorVisibilityWeatherLabel()
            val isDarkEvening = curHour >= 18 || curHour < 5 || (curHour == 5 && Calendar.getInstance().get(Calendar.MINUTE) <= 30)
            if (poorVis != null) {
                headlightRemindedThisTrip = true
                val suffix = if (canHeadlightsOn == false) {
                    "đèn xe hiện đang tắt, mình nhớ bật đèn chiếu gần và đèn sương mù cho xe đối diện dễ thấy nhé!"
                } else {
                    "mình nhớ kiểm tra bật đèn chiếu gần và đèn sương mù cho xe đối diện dễ thấy nhé!"
                }
                speak("${activeOwnerName()} ơi ngoài trời đang có $poorVis, $suffix")
            } else if (isDarkEvening) {
                headlightRemindedThisTrip = true
                val suffix = if (canHeadlightsOn == false) {
                    "đèn xe hiện đang tắt, mình nhớ bật đèn chiếu gần nhé!"
                } else {
                    "mình nhớ kiểm tra bật đèn chiếu gần nhé!"
                }
                speak("${activeOwnerName()} ơi trời đang tối rồi, $suffix")
            }
        }

        // 11. Tự ghim vị trí đỗ xe & nhắc kiểm tra đồ đạc / hàng ghế sau / phanh tay khi dừng xe cuối chuyến (cả OBD2 và không OBD2)
        val requiredStopTicks = if (data.isOxproStandalone) 20 else 2
        if (isVehicleActive && data.tripDurationSec >= 90L) {
            wasDrivingEngineOn = true
            engineOffStreak = 0
        } else if (wasDrivingEngineOn && !isVehicleActive && (liveSpd ?: 0) <= 2) {
            engineOffStreak++
            if (prefs.exitReminderEnabled && !exitFarewellSpokenThisTrip && engineOffStreak >= requiredStopTicks && now - lastExitFarewellMs >= 10 * 60_000L) {
                exitFarewellSpokenThisTrip = true
                lastExitFarewellMs = now
                OnlineQuickLookupEngine.getBestAvailableCoords(appContext)?.let { (lat, lon) ->
                    prefs.lastParkedLat = lat
                    prefs.lastParkedLon = lon
                    prefs.lastParkedTimeMs = now
                }
                val stopNotes = prefs.consumeAllStopReminders()
                val noteSuffix = if (stopNotes.isNotEmpty()) {
                    " À, lúc nãy dặn em nhắc việc này lúc dừng xe: ${stopNotes.joinToString("; ")} nhé!"
                } else ""
                prefs.parkedTimerStartMs = now
                val calNow = java.util.Calendar.getInstance()
                val minOfDay = calNow.get(java.util.Calendar.HOUR_OF_DAY) * 60 + calNow.get(java.util.Calendar.MINUTE)
                val isSchoolWindow = (minOfDay in (6 * 60 + 30)..(8 * 60 + 30)) || (minOfDay in (16 * 60)..(18 * 60))
                val backseatPhrase = if (prefs.childBackseatReminderEnabled && isSchoolWindow) {
                    "và đặc biệt kiểm tra kỹ hàng ghế sau xem có trẻ nhỏ hay đồ đạc gì không nhé"
                } else {
                    "và nhìn lại hàng ghế sau nhé"
                }
                speak("Tới nơi rồi ${activeOwnerName()} ơi! Nhớ về số P, kéo phanh tay, tắt đèn xe, lên hết kính $backseatPhrase — em đã ghim sẵn chỗ đỗ xe và bấm giờ gửi xe rồi!$noteSuffix")
            }
        }

        // 9A. Cảnh báo nhẹ 1 lần nếu đang chạy có OBD2 mà bị lỏng/rớt kết nối giữa chuyến (>= 12s)
        if (!data.isOxproStandalone) {
            hadObdThisTrip = true
            obdLostStartMs = 0L
        } else if (hadObdThisTrip && !obdDisconnectWarnedThisTrip) {
            if (obdLostStartMs == 0L) obdLostStartMs = now
            if (now - obdLostStartMs >= 12_000L) {
                obdDisconnectWarnedThisTrip = true
                speak("${activeOwnerName()} ơi, cục theo dõi động cơ OBD2 vừa bị lỏng hoặc mất kết nối — tạm thời em chỉ theo dõi GPS thôi, lúc dừng xe nhớ ấn chặt lại dưới vô-lăng nhé!")
            }
        }

        // 9B. Cảnh báo đường xóc/ổ gà từ cảm biến đầu OXPRO (chống lặp 10 phút)
        if (data.roughRoadEventMs > 0L && data.roughRoadEventMs != lastHandledRoughRoadEventMs && speed >= 20) {
            lastHandledRoughRoadEventMs = data.roughRoadEventMs
            if (now - lastRoughRoadWarnMs >= 10 * 60_000L) {
                lastRoughRoadWarnMs = now
                speak("${activeOwnerName()} ơi đường hơi xóc, giảm nhẹ ga và giữ chắc tay lái để êm lốp và gầm xe nhé!")
            }
        }

        // 10. Chú thích độ cao vùng núi khi nước nóng
        if (prefs.altitudeSlopeEnabled && (data.altitudeM ?: 0) >= 800 && (ect ?: 0) >= prefs.ectWarnTempC) {
            activeMessages.add("Độ cao ${data.altitudeM}m")
        }

        // 11. Giám sát trượt dây đai CVT7 (JF015E) & bảo vệ máy nguội tua cao (v2.9.0)
        val thrPct = data.throttlePct ?: 0.0
        val rpmNow = rpm ?: 0
        val slopeNow = data.slopePct ?: 0.0
        val suspectCvtSlip = speed >= 25 && rpmNow >= 3800 && thrPct >= 20.0 && thrPct < 55.0 && slopeNow > -3.5 && slopeNow < 6.0 && (rpmNow.toDouble() / speed.toDouble()) > 95.0
        if (suspectCvtSlip) {
            if (cvtSlipStartMs == 0L) cvtSlipStartMs = now
            if (now - cvtSlipStartMs >= 4000L) {
                if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                activeMessages.add("Nghi trượt đai CVT (RPM cao)")
                OfflineVietnameseBrain.recordCarHealthSymptom(
                    title = "Nghi trượt dây đai hoặc nóng hộp số CVT",
                    technicalDetail = "Vòng tua máy đang cao bất thường ($rpmNow vòng một phút ở tốc độ $speed cây một giờ), dấu hiệu dầu hộp số CVT Jatco JF015E bị nóng hoặc trượt dây đai thép. ${activeOwnerName()} nhả nhẹ ga chạy êm cho dịu hộp số, và kiểm tra lịch thay dầu CVT chuẩn NS-3 mỗi 4 vạn cây nhé."
                )
                if (now - lastCvtSlipWarnMs >= 180_000L) {
                    speak("${activeOwnerName()} ơi vòng tua em đang vọt cao bất thường so với tốc độ, nghi hộp số CVT bị nóng hoặc trượt đai rồi! Nhả nhẹ ga chạy dịu lại giúp em nhé!")
                    lastCvtSlipWarnMs = now
                }
            }
        } else {
            cvtSlipStartMs = 0L
        }

        if (ect != null && ect < 60 && rpmNow >= 3200 && isEngineRunning) {
            if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
            activeMessages.add("Máy còn nguội (${ect}°C)")
            if (now - lastColdRpmWarnMs >= 120_000L) {
                speak("${activeOwnerName()} ơi máy em mới $ect độ còn hơi lạnh, đi nhẹ chân ga dưới 2500 vòng một lát cho nhớt bơm đều đã nhé!")
                lastColdRpmWarnMs = now
            }
        }

        // 12. Trí tuệ Offline màn OXPRO (chạy mượt cả khi CHƯA cắm OBD2 Vgate):
        // 12A. Cảnh báo đổ dốc tinh gọn, hạn chế nói thừa và CHẶN báo trễ khi dốc đang thoải dần/sắp hết
        val isEngineBrakingInL = !data.isOxproStandalone && (rpm != null && rpm >= 2400 && (data.throttlePct ?: 100.0) <= 18.0)
        val notEngineBrakingInL = data.isOxproStandalone || (!data.isLongDownhillD && !isEngineBrakingInL)
        // Chỉ phát giọng nói nếu dốc đang duy trì hoặc gắt thêm (KHÔNG đang giảm độ dốc nhanh về 0%)
        val slopeStillHoldingOrSteepening = slopeNow <= prevSlopeForDownhill + 1.2
        val lastAnyDownhillMs = maxOf(lastDownhillSpokenMs, lastGpsDownhillWarnMs, lastSteepDownhillWarnMs)

        // Tầng gắt (<= -10%, >= 15 km/h, xác nhận nhanh 4s) & quá gắt (<= -13%, >= 12 km/h, xác nhận nhanh 3s)
        val isExtremeDownhill = slopeNow <= -13.0 && speed >= 12
        val isVerySteepDownhill = slopeNow <= -10.0 && speed >= 15
        if (prefs.downhillAlertEnabled && notEngineBrakingInL && (isExtremeDownhill || isVerySteepDownhill)) {
            if (steepDownhillStartMs == 0L) steepDownhillStartMs = now
            val confirmMs = if (isExtremeDownhill) 3_000L else 4_000L
            val warnCooldown = if (isExtremeDownhill) 180_000L else 300_000L
            if (now - steepDownhillStartMs >= confirmMs) {
                if (isExtremeDownhill) {
                    overallLevel = AlertLevel.DANGER
                    activeMessages.add(String.format(Locale.US, "Dốc quá gắt %.1f%% (Về số L)", slopeNow))
                } else {
                    if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                    activeMessages.add(String.format(Locale.US, "Dốc gắt %.1f%% (Về số L)", slopeNow))
                }
                if (slopeStillHoldingOrSteepening && now - lastAnyDownhillMs >= warnCooldown) {
                    val pctInt = kotlin.math.abs(slopeNow).toInt()
                    if (isExtremeDownhill) {
                        speak("${activeOwnerName()} ơi dốc quá gắt hơn $pctInt phần trăm, về số L ghìm máy ngay nhé!", urgent = true)
                    } else {
                        speak("${activeOwnerName()} ơi dốc gắt khoảng $pctInt phần trăm, về số L ghìm máy cho đỡ nóng phanh nhé!")
                    }
                    lastSteepDownhillWarnMs = now
                    lastGpsDownhillWarnMs = now
                    lastDownhillSpokenMs = now
                }
            }
        } else {
            steepDownhillStartMs = 0L
        }

        // Tầng đổ dốc dài vừa (<= -7.5%, 35..70 km/h, xác nhận 10s, khóa lặp chung 5 phút)
        if (prefs.downhillAlertEnabled && notEngineBrakingInL && !isVerySteepDownhill && slopeNow <= -7.5 && speed in 35..70) {
            if (gpsDownhillStartMs == 0L) gpsDownhillStartMs = now
            if (now - gpsDownhillStartMs >= 10_000L) {
                if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
                activeMessages.add(String.format(Locale.US, "Đổ dốc %.1f%% (Về số L)", slopeNow))
                if (slopeStillHoldingOrSteepening && now - lastAnyDownhillMs >= 300_000L) {
                    val pctInt = kotlin.math.abs(slopeNow).toInt()
                    speak("${activeOwnerName()} ơi đoạn này đổ dốc khoảng $pctInt phần trăm, về số L ghìm máy cho êm phanh nhé!")
                    lastGpsDownhillWarnMs = now
                    lastDownhillSpokenMs = now
                }
            }
        } else {
            gpsDownhillStartMs = 0L
        }

        // 1 mốc động viên duy nhất, tiết chế: chỉ khen khi vừa vượt trọn con đèo thực sự dài (>= 90s liên tục |slope| >= 6%, khóa lặp 30 phút)
        if (kotlin.math.abs(slopeNow) >= 6.0 && speed >= 15) {
            if (longPassStartMs == 0L) longPassStartMs = now
            if (now - longPassStartMs >= 90_000L) longPassQualified = true
        } else if (kotlin.math.abs(slopeNow) < 2.2 && speed >= 15) {
            if (longPassQualified && overallLevel == AlertLevel.NORMAL && now - lastMountainPraiseMs >= 1_800_000L) {
                speak("${activeOwnerName()} vừa qua trọn đoạn đèo dài rất êm và an toàn rồi, tiếp tục giữ phong độ nhé!")
                lastMountainPraiseMs = now
            }
            longPassStartMs = 0L
            longPassQualified = false
        } else if (kotlin.math.abs(slopeNow) < 3.5) {
            longPassStartMs = 0L
        }
        prevSlopeForDownhill = slopeNow

        // 12B. Huấn luyện lái êm bằng gia tốc kế IMU (bỏ qua khi vừa qua đường xóc/ổ gà 5 giây gần nhất)
        val recentRoughRoad = data.roughRoadEventMs > 0L && (now - data.roughRoadEventMs) <= 5_000L
        if (speed >= 25 && !recentRoughRoad && now - lastImuCoachMs >= 180_000L) {
            if (data.hardBrakeEventMs > 0L && now - data.hardBrakeEventMs <= 2000L) {
                lastImuCoachMs = now
                activeMessages.add("Phanh gấp (${String.format(Locale.US, "%.2fg", data.gForce)})")
                speak("Úi vừa phanh hơi gấp ${activeOwnerName()} ơi! Mình giữ khoảng cách thoáng hơn chút cho êm xe và an toàn nha!")
            } else if (data.sharpCornerEventMs > 0L && now - data.sharpCornerEventMs <= 2000L) {
                lastImuCoachMs = now
                activeMessages.add("Cua gắt (${String.format(Locale.US, "%.2fg", data.gForce)})")
                speak("Khúc cua vừa rồi hơi gắt ${activeOwnerName()} nhỉ! Vào cua sau mình giảm nhẹ tốc độ trước một chút cho bám đường thật êm nhé!")
            }
        }

        // 12B2. Nhắc thông minh về nhiệt độ & độ thoáng khí trong cabin (không dùng cảm biến ngoài, tránh trùng cảnh báo giao thông)
        val ambC = data.ambientTempC
        val iatC = data.intakeTempC
        val huTempNow = data.headUnitTempC
        // (a) Xả khí nóng cabin đầu chuyến khi trời nắng gắt / táp-lô nóng
        if (isVehicleActive && !hotCabinRemindedThisTrip && data.tripDurationSec in 15L..120L) {
            val hotSignalC = when {
                ambC != null && ambC >= 34 -> ambC
                ambC == null && huTempNow != null && huTempNow >= 58 -> huTempNow
                ambC == null && iatC != null && iatC >= 46 -> iatC
                else -> null
            }
            if (hotSignalC != null) {
                hotCabinRemindedThisTrip = true
                val detail = if (ambC != null) "nhiệt độ ngoài trời đang khoảng $ambC độ C" else "táp-lô và khoang xe đang khá nóng"
                speak("${activeOwnerName()} ơi $detail, mình hé nhẹ kính tầm một phút xả khí nóng trong cabin rồi bật điều hòa cho nhanh mát và đỡ tốn xăng nhé!", queueAdd = true)
            }
        }
        // (b) Nhắc sấy kính / lấy gió ngoài khi trời lạnh dễ hấp hơi kính lái
        if (isVehicleActive && !coldFogRemindedThisTrip && data.tripDurationSec in 30L..240L && ambC != null && ambC <= 16) {
            coldFogRemindedThisTrip = true
            speak("${activeOwnerName()} ơi ngoài trời đang hơi lạnh tầm $ambC độ C, nếu kính lái có dấu hiệu mờ hơi nước thì bật sấy kính hoặc lấy gió ngoài một chút cho thật rõ đường nhé!", queueAdd = true)
        }
        // (c) Nhắc lấy gió ngoài chống bí cabin & tích CO2 gây buồn ngủ khi đóng kín chạy liên tục >= 50 phút
        if (isVehicleActive && speed >= 15 && data.tripDurationSec >= 3000L && (lastFreshAirWarnMs == 0L || now - lastFreshAirWarnMs >= 55 * 60_000L)) {
            lastFreshAirWarnMs = now
            val mins = data.tripDurationSec / 60L
            speak("${activeOwnerName()} ơi mình chạy kín cửa được khoảng $mins phút rồi đấy, chuyển sang lấy gió ngoài tầm 2 đến 3 phút hoặc hé nhẹ kính cho không khí trong xe thật thoáng, đỡ buồn ngủ nhé!")
        }

        // 12C. Bảo vệ màn hình OXPRO X360 chống quá nhiệt SoC mùa hè (>= 80°C)
        val huTemp = data.headUnitTempC
        if (huTemp != null && huTemp >= 80) {
            if (overallLevel == AlertLevel.NORMAL) overallLevel = AlertLevel.WARNING
            activeMessages.add("Màn OXPRO nóng ${huTemp}°C")
            OfflineVietnameseBrain.recordCarHealthSymptom(
                title = "Màn hình OXPRO bị nóng ($huTemp°C)",
                technicalDetail = "Chip màn hình Android OXPRO X360 đang ở mức $huTemp độ C (ngưỡng mát dưới 75 độ). ${activeOwnerName()} hướng nhẹ cửa gió điều hòa lên táp lô hoặc giảm độ sáng màn hình để tránh đơ lag và bảo vệ chip nhé."
            )
            if (now - lastHeadUnitOverheatMs >= 600_000L) {
                lastHeadUnitOverheatMs = now
                speak("${activeOwnerName()} ơi đầu màn hình OXPRO đang nóng $huTemp độ C rồi, xoay nhẹ cửa gió điều hòa lên táp lô thổi mát cho em nó đỡ lag nhé!")
            }
        }

        if (data.isHeavyClimb && overallLevel == AlertLevel.NORMAL) {
            activeMessages.add("Đang leo dốc tải nặng")
        }

        return overallLevel to activeMessages.joinToString(" • ")
    }

    /**
     * Điều chỉnh ngữ điệu giọng nói tự nhiên theo cảm xúc của câu trả lời:
     * - Cảnh báo khẩn: dứt khoát, nhanh nhẹ (+5% tốc độ, +2% cao độ).
     * - Vui vẻ / trêu đùa / đố vui / khen: tươi tắn, sáng giọng (+3% tốc độ, +5% cao độ).
     * - Đồng cảm / mệt mỏi / đêm khuya: nhẹ nhàng, trầm ấm (-5% tốc độ, -3% cao độ).
     */
    /**
     * Tách câu dài thành từng nhịp câu nói tự nhiên (<= 4 nhịp) để chèn khoảng thở 175–230ms,
     * giúp Google TTS đọc truyền cảm giống người nói chuyện thay vì đọc một hơi đều đều.
     */
    private fun splitNaturalSpeechChunks(spoken: String): List<String> {
        if (spoken.length < 75) return listOf(spoken)
        val rawParts = spoken.split(REGEX_SENTENCE_SPLIT)
            .map { it.trim() }
            .filter { it.isNotBlank() }
        if (rawParts.size <= 1) return listOf(spoken)
        val merged = mutableListOf<String>()
        var buf = ""
        for (p in rawParts) {
            if (buf.isEmpty()) {
                buf = p
            } else if (buf.length < 32 && merged.size < 3) {
                buf = "$buf $p"
            } else {
                merged.add(buf)
                buf = p
            }
        }
        if (buf.isNotEmpty()) merged.add(buf)
        return if (merged.size > 4) {
            merged.take(3) + listOf(merged.drop(3).joinToString(" "))
        } else {
            merged
        }
    }

    /**
     * Tự động phát hiện đoạn vần thơ / ca dao (lục bát 6-8, song thất lục bát, thơ 4-5-7-8 chữ hoặc vần lưng/vần chân)
     * lẫn trong câu trả lời bình thường, tách riêng thành các chặng Văn xuôi <-> Thơ để TtsAlertEngine
     * chủ động chuyển giọng ngâm thơ chậm ấm + bật nhạc đệm ngũ cung đúng lúc và tắt mượt khi hết thơ.
     */
    private fun splitProseAndPoetrySegments(raw: String): List<SpeechSegment> {
        val normalizedNewlines = raw.replace("\r\n", "\n").replace("\r", "\n")
        val rawLines = if (normalizedNewlines.contains("\n")) {
            normalizedNewlines.split("\n").map { it.trim() }
        } else if (normalizedNewlines.contains(" / ")) {
            normalizedNewlines.split(" / ").map { it.trim() }
        } else {
            return listOf(SpeechSegment(isPoetry = false, lines = listOf(raw.trim())))
        }

        fun wordCount(line: String): Int =
            line.replace(REGEX_POETRY_PUNCT_DASH, " ")
                .trim()
                .split(REGEX_WHITESPACE)
                .count { it.isNotBlank() }

        fun isVerseCandidate(line: String): Boolean {
            if (line.isBlank()) return false
            val low = line.lowercase(Locale("vi", "VN"))
            // Loại bỏ dòng chứa thông số kỹ thuật / lệnh / câu dẫn lời
            if (REGEX_TECH_LINE.containsMatchIn(low)) {
                return false
            }
            if (line.endsWith(":")) return false
            val wc = wordCount(line)
            return wc in 4..10
        }

        fun extractVowelRhyme(word: String): String {
            val folded = foldSimple(word).replace(REGEX_NON_AZ, "")
            val m = REGEX_VOWEL_TAIL.find(folded)
            return m?.value ?: folded.takeLast(2)
        }

        fun hasPoeticRhythmOrRhyme(block: List<String>): Boolean {
            val nonBlank = block.filter { it.isNotBlank() }
            if (nonBlank.size < 2) return false
            val counts = nonBlank.map { wordCount(it) }
            // 1. Lục bát (6-8 hoặc 6-8-6-8)
            var lucBatPairs = 0
            for (i in 0 until counts.size - 1) {
                if (counts[i] in 5..7 && counts[i + 1] in 7..9 && counts[i + 1] >= counts[i] + 1) {
                    lucBatPairs++
                }
            }
            if (lucBatPairs >= 1) return true
            // 2. Thể thơ đều chữ (4, 5, 7, 8 chữ — độ lệch <= 1)
            val minC = counts.minOrNull() ?: 0
            val maxC = counts.maxOrNull() ?: 0
            if (nonBlank.size >= 3 && minC in 4..8 && (maxC - minC) <= 1) return true
            // 3. Kiểm tra vần tiếng Việt (vần chân hoặc vần lưng chữ thứ 6) giữa 2 câu liền kề
            for (i in 0 until nonBlank.size - 1) {
                val w1 = nonBlank[i].replace(REGEX_POETRY_PUNCT, "").trim().split(REGEX_WHITESPACE)
                val w2 = nonBlank[i + 1].replace(REGEX_POETRY_PUNCT, "").trim().split(REGEX_WHITESPACE)
                val r1 = w1.lastOrNull()?.let { extractVowelRhyme(it) }.orEmpty()
                if (r1.length >= 2) {
                    val r2End = w2.lastOrNull()?.let { extractVowelRhyme(it) }.orEmpty()
                    val r2Sixth = w2.getOrNull(5)?.let { extractVowelRhyme(it) }.orEmpty()
                    if (r1 == r2End || r1 == r2Sixth) return true
                }
            }
            return false
        }

        val segments = mutableListOf<SpeechSegment>()
        val proseBuf = mutableListOf<String>()
        var i = 0
        while (i < rawLines.size) {
            if (isVerseCandidate(rawLines[i])) {
                val block = mutableListOf<String>()
                var j = i
                while (j < rawLines.size) {
                    val cur = rawLines[j]
                    if (isVerseCandidate(cur)) {
                        block.add(cur)
                        j++
                    } else if (cur.isBlank() && j + 1 < rawLines.size && isVerseCandidate(rawLines[j + 1])) {
                        // Dòng trống ngăn cách 2 khổ thơ -> giữ lại dấu ngắt khổ
                        block.add("")
                        j++
                    } else {
                        break
                    }
                }
                if (hasPoeticRhythmOrRhyme(block)) {
                    if (proseBuf.isNotEmpty()) {
                        segments.add(SpeechSegment(isPoetry = false, lines = listOf(proseBuf.joinToString(" "))))
                        proseBuf.clear()
                    }
                    segments.add(SpeechSegment(isPoetry = true, lines = block))
                    i = j
                    continue
                }
            }
            if (rawLines[i].isNotBlank()) {
                proseBuf.add(rawLines[i])
            }
            i++
        }
        if (proseBuf.isNotEmpty()) {
            segments.add(SpeechSegment(isPoetry = false, lines = listOf(proseBuf.joinToString(" "))))
        }
        return if (segments.isEmpty()) listOf(SpeechSegment(isPoetry = false, lines = listOf(raw.trim()))) else segments
    }

    private fun applyDynamicProsody(rawMessage: String, isPoetry: Boolean = false) {
        val engine = tts ?: return
        // Khóa cứng đúng 1 giọng đọc offline trước mỗi lượt nói -> chống Google TTS nhảy giữa giọng online (-network) và offline (-local)
        ensureLockedVoice(engine)
        val baseRate = prefs.ttsSpeechRate.coerceIn(0.65f, 1.45f)
        val basePitch = prefs.ttsPitch.coerceIn(0.70f, 1.35f)
        if (isPoetry) {
            // Giọng ngâm thơ khoan thai nhưng giữ nguyên cao độ giọng gốc để không nghe như đổi sang người khác
            runCatching {
                engine.setSpeechRate((baseRate * 0.90f).coerceIn(0.65f, 1.25f))
                engine.setPitch(basePitch)
            }
            return
        }
        val low = rawMessage.lowercase(Locale("vi", "VN"))
        val isUrgent = listOf("khẩn cấp", "tấp lề", "quá nóng", "mất phanh", "bó máy", "nguy hiểm", "tắt máy ngay").any { low.contains(it) }
        val isGentle = listOf("hít sâu", "đừng bực", "nghỉ ngơi", "buồn ngủ", "mệt rồi", "vất vả", "khuya rồi").any { low.contains(it) }

        // Giữ nguyên cao độ (basePitch) 100% và chỉ chỉnh tốc độ siêu nhẹ để chất giọng nhất quán tuyệt đối
        val rateMul = when {
            isUrgent -> 1.02f
            isGentle -> 0.97f
            else -> 1.0f
        }
        runCatching {
            engine.setSpeechRate((baseRate * rateMul).coerceIn(0.65f, 1.45f))
            engine.setPitch(basePitch)
        }
    }

    private fun normalizeForVietnameseTts(raw: String): String {
        var out = raw
        for ((rx, rep) in TTS_NORMALIZE_RULES) {
            out = out.replace(rx, rep)
        }
        out = out
            .replace("°C", " độ xê")
            .replace("—", ", ")
            .replace("–", ", ")
            .replace(" - ", ", ")
        return if (prefs.ttsSoftPausesEnabled) {
            out.replace(REGEX_SOFT_PAUSE, "$1, ")
                .replace(REGEX_MULTI_COMMA, ", ")
        } else {
            out
        }
    }

    fun speak(message: String, force: Boolean = false, queueAdd: Boolean = false, urgent: Boolean = false) {
        if ((inEvaluateAlert || urgent) && message.isNotBlank() && !isBenignNonAlertSpeech(message)) {
            runCatching { onAlertSpoken?.invoke(message.trim(), urgent) }
        }
        if (!force && !prefs.ttsEnabled) return
        // Chế độ Yên tĩnh tạm thời (bé đang ngủ / im lặng 60 phút): chặn nhắc vặt nhưng VẪN giữ cảnh báo khẩn cấp (urgent = true)
        if (!force && !urgent && prefs.isQuietModeActive()) return
        val audioMode = runCatching { audioManager.mode }.getOrDefault(AudioManager.MODE_NORMAL)
        val btScoActive = runCatching { audioManager.isBluetoothScoOn }.getOrDefault(false)
        if (!force && !urgent && (audioMode == AudioManager.MODE_IN_CALL || audioMode == AudioManager.MODE_RINGTONE || (audioMode == AudioManager.MODE_IN_COMMUNICATION && btScoActive))) return
        // Nhường đường cho cảnh báo giao thông Vietmap Live / bản đồ dẫn đường: không nói đè, đợi xong + 1.8s mới nhắc (riêng cảnh báo khẩn cấp DANGER luôn ưu tiên đọc ngay!)
        val now = System.currentTimeMillis()
        if (!force && !urgent && isExternalNavBusy(now)) {
            deferredAfterNav = DeferredSpeech(message, queueAdd, now + 12_000L)
            mainHandler.removeCallbacks(deferredNavRunnable)
            mainHandler.postDelayed(deferredNavRunnable, 600L)
            return
        }
        if (FadilMelodyHumEngine.isHumming) FadilMelodyHumEngine.stop()
        val spoken = normalizeForVietnameseTts(message)
        if (spoken.isBlank()) return

        // Tự kiểm tra 1: Chống nuốt tiếng ngay sau khi Mic / nút nghe vô lăng vừa đóng (< 680ms) trên đầu FYT/OXPRO
        // Đợi SpeechRecognizer hủy hẳn phiên thu âm & nhạc ổn định trước khi app chiếm lại kênh Navi Mix
        val sinceMicClosed = now - lastMicReleasedMs
        if (lastMicReleasedMs > 0L && sinceMicClosed in 0L..679L) {
            val waitMs = (680L - sinceMicClosed).coerceIn(150L, 680L)
            delayedAfterMicRunnable?.let { mainHandler.removeCallbacks(it) }
            val r = Runnable {
                delayedAfterMicRunnable = null
                speak(message, force = force, queueAdd = queueAdd, urgent = urgent)
            }
            delayedAfterMicRunnable = r
            mainHandler.postDelayed(r, waitMs)
            return
        }

        // Tự kiểm tra 2: Tự gỡ kẹt cờ isSpeakingNow nếu thực tế Google TTS & AudioTrack đã dừng (> 1.2s)
        if (isSpeakingNow && (now - lastSpokenStartMs) > 1_200L) {
            val actuallySpeaking = isAudioCurrentlyPlaying()
            if (!actuallySpeaking) {
                isSpeakingNow = false
                onTtsSpeakingChanged?.invoke(false)
                abandonFocus()
            }
        }

        // Chống nói lặp trùng:
        // - Nhắc vặt / thông báo không khẩn cấp (!urgent && !force): chặn lặp cùng câu hoặc cùng mẫu câu trong 3 phút,
        //   và gom chung các câu cảnh báo đổ dốc/số L trùng chủ đề trong 2.5 phút.
        // - Phản hồi lệnh trực tiếp (force && !urgent): chặn nói đúp cùng 1 câu trong 3.5 giây (khi callback/ASR bắn 2 nhịp).
        // - Cảnh báo khẩn cấp (urgent = true): chỉ chặn lặp tức thời trong 2.5 giây.
        val exactKey = foldSimple(message)
        val templateKey = exactKey.replace(REGEX_DIGITS_RUN, "#")
        val topicKey = when {
            !urgent && !force && (exactKey.contains("do doc") || exactKey.contains("so l ghim may")) -> "topic:steep_downhill"
            !urgent && !force && (exactKey.contains("day an toan") && exactKey.contains("phanh tay")) -> "topic:takeoff_safety"
            !urgent && !force && (exactKey.contains("duong hoi xoc") || exactKey.contains("giam nhe ga")) -> "topic:road_bump"
            !urgent && !force && (exactKey.contains("phanh hoi gap") || exactKey.contains("khuc cua vua roi")) -> "topic:driving_style"
            else -> null
        }
        if (exactKey.length >= 6) {
            synchronized(recentSpeechLock) {
                val exactWindowMs = when {
                    urgent -> 2_500L
                    force -> 3_500L
                    else -> 180_000L
                }
                val lastExact = recentExactSpokenAtMs[exactKey]
                if (lastExact != null && now - lastExact < exactWindowMs) {
                    return
                }
                if (!urgent && !force) {
                    val lastTpl = recentTemplateSpokenAtMs[templateKey]
                    if (lastTpl != null && now - lastTpl < 150_000L) {
                        return
                    }
                    if (topicKey != null) {
                        val lastTopic = recentTemplateSpokenAtMs[topicKey]
                        if (lastTopic != null && now - lastTopic < 150_000L) {
                            return
                        }
                    }
                }
                recentExactSpokenAtMs[exactKey] = now
                if (recentExactSpokenAtMs.size > 28) {
                    recentExactSpokenAtMs.entries.iterator().let { it.next(); it.remove() }
                }
                if (!urgent && !force) {
                    recentTemplateSpokenAtMs[templateKey] = now
                    if (topicKey != null) recentTemplateSpokenAtMs[topicKey] = now
                    while (recentTemplateSpokenAtMs.size > 28) {
                        recentTemplateSpokenAtMs.entries.iterator().let { it.next(); it.remove() }
                    }
                }
            }
        }

        if (!isTtsReady || tts == null) {
            pendingRetrySpeech = spoken
            reinitTtsEngine()
            return
        }
        val segments = splitProseAndPoetrySegments(message)
        // Nếu đang đọc dở và yêu cầu nối tiếp (queueAdd) -> chỉ đưa vào hàng đợi để onDone tự đọc nối, tránh xếp trùng đoạn giống hệt!
        if (queueAdd && isSpeakingNow) {
            synchronized(pendingSegments) {
                val existingTexts = pendingSegments.map { foldSimple(it.lines.joinToString(" ")) }.toSet()
                val uniqueNew = segments.filter { foldSimple(it.lines.joinToString(" ")) !in existingTexts }
                if (uniqueNew.isEmpty()) return
                while (pendingSegments.size >= 6) pendingSegments.removeFirst()
                pendingSegments.addAll(uniqueNew)
            }
            val appendedNorm = (lastSpokenNorm + " " + foldSimple(message) + " " + foldSimple(spoken)).trim()
            lastSpokenNorm = if (appendedNorm.length > 900) appendedNorm.takeLast(900) else appendedNorm
            return
        }
        acquireFocusAndDuckMusic()
        val mode = if (queueAdd) TextToSpeech.QUEUE_ADD else TextToSpeech.QUEUE_FLUSH
        // Lưu câu hiện tại để tự hồi sinh Google TTS 1 lần nếu bị rớt tiếng lúc đầu xe lag / mở Cam 360
        if (spoken != lastActiveSpeechForRetry) {
            ttsAsyncErrorRetryCount = 0
        }
        lastActiveSpeechForRetry = spoken
        // Khóa mic NGAY LẬP TỨC trước khi phát tiếng để không bao giờ lọt âm tiết đầu tiên của chính mình
        isSpeakingNow = true
        wasInterruptedByBargeIn = false
        lastSpokenStartMs = System.currentTimeMillis()
        lastSpokenNorm = foldSimple(message) + " " + foldSimple(spoken)
        onTtsSpeakingChanged?.invoke(true)

        // Tự động tách văn xuôi <-> vần thơ (lục bát / 4-5-7-8 chữ / ca dao) để tự bật nhịp ngâm thơ & nhạc đệm êm đúng đoạn
        synchronized(pendingSegments) {
            if (!queueAdd) pendingSegments.clear()
            pendingSegments.addAll(segments)
        }
        speechSessionSeq.incrementAndGet()
        cancelPendingPrimer()
        releasePrimerTrack()
        if (!queueAdd) {
            stopActivePcmSpeech()
        }
        dispatchSpeakNextSegment(mode, spoken)
    }

    private fun dispatchSpeakNextSegment(mode: Int, fallbackSpoken: String) {
        val res = speakNextSegment(mode)
        if (res != TextToSpeech.SUCCESS) {
            cancelTtsStuckWatchdog()
            synchronized(pendingSegments) { pendingSegments.clear() }
            FadilMelodyHumEngine.stopSoftPoetryPad()
            isSpeakingNow = false
            onTtsSpeakingChanged?.invoke(false)
            abandonFocus()
            // Đầu Android ngủ sâu S3 có thể ngắt dịch vụ Google TTS -> tự khởi tạo lại và đọc ngay
            pendingRetrySpeech = fallbackSpoken
            reinitTtsEngine()
        }
    }

    private fun cancelPendingPrimer() {
        pendingPrimerRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingPrimerRunnable = null
    }

    private fun releasePrimerTrack() {
        mainHandler.removeCallbacks(primerReleaseRunnable)
        val old = activePrimerTrack ?: return
        activePrimerTrack = null
        runCatching {
            dspPrimerExecutor.execute {
                runCatching { old.stop() }
                runCatching { old.release() }
            }
        }
    }

    private fun fireDspGatePrimer(attrs: AudioAttributes) {
        mainHandler.removeCallbacks(primerReleaseRunnable)
        runCatching {
            dspPrimerExecutor.execute {
                runCatching {
                    val prev = activePrimerTrack
                    activePrimerTrack = null
                    if (prev != null) {
                        runCatching { prev.stop() }
                        runCatching { prev.release() }
                    }
                    val sampleRate = 16_000
                    val sampleCount = (sampleRate * 460) / 1000 // 460ms (phủ chồng 140ms lên lúc TTS bắt đầu ở mốc 320ms)
                    val pcm = ShortArray(sampleCount) { i ->
                        // Dither siêu nhỏ ±6 (~ -74 dBFS): hoàn toàn im lặng với tai người nhưng đủ đánh thức cổng chống ồn/DSP của MCU FYT
                        if ((i and 1) == 0) 6.toShort() else (-6).toShort()
                    }
                    val track = AudioTrack.Builder()
                        .setAudioAttributes(attrs)
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(sampleRate)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .build()
                        )
                        .setBufferSizeInBytes(pcm.size * 2)
                        .setTransferMode(AudioTrack.MODE_STATIC)
                        .build()
                    track.write(pcm, 0, pcm.size)
                    track.play()
                    activePrimerTrack = track
                    mainHandler.postDelayed(primerReleaseRunnable, 540L)
                }
            }
        }
    }

    private fun speakNextSegment(firstMode: Int): Int {
        val seg = synchronized(pendingSegments) {
            if (pendingSegments.isEmpty()) return TextToSpeech.SUCCESS
            pendingSegments.removeFirst()
        }
        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        }
        if (seg.isPoetry) {
            // Bật nhạc đệm ngũ cung siêu êm & chuyển sang giọng ngâm thơ chậm ấm, ngắt nhịp từng câu thơ
            FadilMelodyHumEngine.startSoftPoetryPad(appContext)
            applyDynamicProsody(seg.lines.joinToString("\n"), isPoetry = true)
            val playable = seg.lines.map { line ->
                if (line.isBlank()) "" else normalizeForVietnameseTts(line)
            }
            val lastTextIdx = playable.indexOfLast { it.isNotBlank() }
            if (lastTextIdx < 0) return speakNextSegment(firstMode)
            val lastUid = "POEM_${UUID.randomUUID()}"
            finalUtteranceId = lastUid
            var res = TextToSpeech.SUCCESS
            var spokenLineOrder = 0
            var firstQueued = true
            for (idx in 0..lastTextIdx) {
                val line = playable[idx]
                if (line.isBlank()) {
                    // Dòng trống giữa 2 khổ thơ -> nghỉ 720ms để nhạc đệm ngân nhẹ
                    runCatching { tts?.playSilentUtterance(720L, TextToSpeech.QUEUE_ADD, "${lastUid}_stanza_$idx") }
                    continue
                }
                val chunkMode = if (firstQueued) firstMode else TextToSpeech.QUEUE_ADD
                firstQueued = false
                val uid = if (idx == lastTextIdx) lastUid else "${lastUid}_$idx"
                res = runCatching { tts?.speak(line, chunkMode, params, uid) }.getOrNull() ?: TextToSpeech.ERROR
                if (res != TextToSpeech.SUCCESS) break
                spokenLineOrder++
                if (idx < lastTextIdx) {
                    val nextIsBlank = playable.getOrNull(idx + 1).isNullOrBlank()
                    if (!nextIsBlank) {
                        // Câu lẻ (câu lục): nghỉ 340ms | Câu chẵn (câu bát/hết cặp): nghỉ 490ms
                        val pauseMs = if (spokenLineOrder % 2 == 1) 340L else 490L
                        runCatching { tts?.playSilentUtterance(pauseMs, TextToSpeech.QUEUE_ADD, "${lastUid}_p$idx") }
                    }
                }
            }
            if (res == TextToSpeech.SUCCESS) {
                val totalChars = playable.sumOf { it.length }
                scheduleTtsStuckWatchdog(totalChars * 165L + 8_000L)
            }
            return res
        } else {
            // Văn xuôi hội thoại tự nhiên -> tắt êm nhạc đệm thơ (nếu vừa đọc xong thơ) và đọc nhịp hội thoại
            FadilMelodyHumEngine.stopSoftPoetryPad()
            val rawText = seg.lines.joinToString(" ").trim()
            val spoken = normalizeForVietnameseTts(rawText)
            if (spoken.isBlank()) return speakNextSegment(firstMode)
            applyDynamicProsody(rawText, isPoetry = false)
            // Đọc văn xuôi liền mạch thành 1 utterance duy nhất (dấu chấm/phẩy tự tạo nhịp nghỉ chuẩn trong Google TTS)
            // -> Tránh lỗi đứt tiếng / nuốt câu đầu do playSilentUtterance liên tiếp trên đầu Android ô tô FYT/OXPRO!
            // Chia câu trả lời AI dài (> 260 ký tự) thành các đoạn gọn theo dấu câu để Google TTS trên Android 10 không bị nuốt/rớt tiếng!
            val chunks = splitLongProseChunks(spoken, maxLen = 260)
            val session = speechSessionSeq.get()
            val cacheDir = runCatching { File(appContext.cacheDir, "tts_pcm").apply { mkdirs() } }.getOrNull()
            // Ưu tiên giọng AI Gemini 3.8 Flash TTS (24 kHz) khi bật, không khóa Offline, có mạng và có Gemini API Key
            if (prefs.geminiTtsEnabled &&
                prefs.ttsPreferOnlineVoice &&
                cacheDir != null &&
                cacheDir.exists() &&
                GeminiFlashTtsEngine.isNetworkAvailable(appContext) &&
                prefs.getGeminiApiKeyList().isNotEmpty()
            ) {
                val gChunks = splitLongProseChunks(spoken, maxLen = 520)
                val gVoice = prefs.geminiTtsVoiceName
                val lastIdx = gChunks.lastIndex
                finalUtteranceId = "GEMINI_TTS_${session}_$lastIdx"
                scheduleTtsStuckWatchdog(spoken.length * 180L + 14_000L)
                runCatching {
                    pcmSpeechExecutor.execute {
                        var anyPlayed = false
                        var anyFallbackQueued = false
                        for (idx in gChunks.indices) {
                            if (wasInterruptedByBargeIn || session != speechSessionSeq.get()) return@execute
                            val wavFile = File(cacheDir, "GTTS_${session}_${idx}_${UUID.randomUUID().toString().take(6)}.wav")
                            val gRes = GeminiFlashTtsEngine.synthesizeToWav(appContext, prefs, gChunks[idx], wavFile, gVoice)
                            if (wasInterruptedByBargeIn || session != speechSessionSeq.get()) {
                                runCatching { wavFile.delete() }
                                return@execute
                            }
                            if (gRes.ok) {
                                anyPlayed = true
                                utteranceStartedConfirmed = true
                                mainHandler.removeCallbacks(ttsStartVerifyRunnable)
                                playSynthesizedWavDirect(
                                    SynthTask(
                                        file = wavFile,
                                        session = session,
                                        isFirst = (idx == 0),
                                        isLast = (idx == lastIdx),
                                        fallbackText = gChunks[idx]
                                    )
                                )
                            } else {
                                runCatching { wavFile.delete() }
                                // Tự lùi mượt về Google TTS nếu hết quota 429 / timeout / rớt mạng
                                anyFallbackQueued = true
                                val fallbackUid = "PROSE_GFB_${session}_$idx"
                                if (idx == lastIdx) finalUtteranceId = fallbackUid
                                mainHandler.post {
                                    if (!wasInterruptedByBargeIn && session == speechSessionSeq.get()) {
                                        val fbRes = runCatching { tts?.speak(gChunks[idx], TextToSpeech.QUEUE_ADD, params, fallbackUid) }.getOrNull()
                                        if (fbRes != TextToSpeech.SUCCESS && idx == lastIdx) {
                                            finishCurrentSpeechSegment()
                                        }
                                    }
                                }
                            }
                        }
                        if (!anyPlayed && !anyFallbackQueued && !wasInterruptedByBargeIn && session == speechSessionSeq.get()) {
                            mainHandler.post { finishCurrentSpeechSegment() }
                        }
                    }
                }
                return TextToSpeech.SUCCESS
            }
            var synthOk = cacheDir != null && cacheDir.exists()
            val queuedSynthIds = mutableListOf<String>()
            if (synthOk && cacheDir != null) {
                val lastIdx = chunks.lastIndex
                finalUtteranceId = "SYNTH_${session}_$lastIdx"
                for (idx in chunks.indices) {
                    val uid = "SYNTH_${session}_${idx}_${UUID.randomUUID().toString().take(6)}"
                    val wavFile = File(cacheDir, "$uid.wav")
                    synthTaskMap[uid] = SynthTask(
                        file = wavFile,
                        session = session,
                        isFirst = (idx == 0),
                        isLast = (idx == lastIdx),
                        fallbackText = chunks[idx]
                    )
                    val sRes = runCatching {
                        tts?.synthesizeToFile(chunks[idx], params, wavFile, uid)
                    }.getOrNull() ?: TextToSpeech.ERROR
                    if (sRes != TextToSpeech.SUCCESS) {
                        synthOk = false
                        break
                    }
                    queuedSynthIds.add(uid)
                }
            }
            if (synthOk) {
                scheduleTtsStartVerify()
                scheduleTtsStuckWatchdog(spoken.length * 155L + 7_000L)
                return TextToSpeech.SUCCESS
            }
            // Fallback an toàn nếu máy TTS không hỗ trợ synthesizeToFile -> phát trực tiếp tts.speak() + mồi DSP
            queuedSynthIds.forEach { uid -> synthTaskMap.remove(uid)?.let { runCatching { it.file.delete() } } }
            fireDspGatePrimer(selectAudioAttributesForDuckMode())
            val baseUid = "PROSE_${UUID.randomUUID()}"
            val lastIdx = chunks.lastIndex
            finalUtteranceId = if (lastIdx <= 0) baseUid else "${baseUid}_$lastIdx"
            var res = TextToSpeech.SUCCESS
            for (idx in chunks.indices) {
                val chunkMode = if (idx == 0) firstMode else TextToSpeech.QUEUE_ADD
                val uid = if (lastIdx <= 0) baseUid else "${baseUid}_$idx"
                res = runCatching { tts?.speak(chunks[idx], chunkMode, params, uid) }.getOrNull() ?: TextToSpeech.ERROR
                if (res != TextToSpeech.SUCCESS) break
            }
            if (res == TextToSpeech.SUCCESS) {
                scheduleTtsStartVerify()
                scheduleTtsStuckWatchdog(spoken.length * 140L + 6_000L)
            }
            return res
        }
    }

    private fun splitLongProseChunks(text: String, maxLen: Int = 260): List<String> {
        val clean = text.trim()
        if (clean.length <= maxLen) return listOf(clean)
        val sentences = clean.split(REGEX_SENTENCE_SPLIT).map { it.trim() }.filter { it.isNotBlank() }
        val result = mutableListOf<String>()
        val cur = StringBuilder()
        fun flushCur() {
            if (cur.isNotEmpty()) {
                result.add(cur.toString().trim())
                cur.setLength(0)
            }
        }
        for (sent in sentences) {
            if (sent.length <= maxLen) {
                if (cur.isEmpty()) {
                    cur.append(sent)
                } else if (cur.length + 1 + sent.length <= maxLen) {
                    cur.append(' ').append(sent)
                } else {
                    flushCur()
                    cur.append(sent)
                }
            } else {
                flushCur()
                // Câu đơn quá dài -> cắt êm theo dấu phẩy/chấm phẩy hoặc khoảng trắng
                var rem = sent
                while (rem.length > maxLen) {
                    val cutComma = rem.lastIndexOf(',', maxLen).coerceAtLeast(rem.lastIndexOf(';', maxLen))
                    val cutSpace = rem.lastIndexOf(' ', maxLen)
                    val cut = when {
                        cutComma >= maxLen / 2 -> cutComma + 1
                        cutSpace >= maxLen / 3 -> cutSpace
                        else -> maxLen
                    }
                    result.add(rem.substring(0, cut).trim())
                    rem = rem.substring(cut).trim()
                }
                if (rem.isNotBlank()) result.add(rem)
            }
        }
        flushCur()
        return if (result.isEmpty()) listOf(clean) else result
    }

    /**
     * Kiểm tra xem đoạn chữ mic vừa thu được có phải tiếng vang lại từ chính loa TTS của Fadil không.
     * Chặn triệt để tình trạng tự nghe nhầm giọng chính mình và tự đối đáp.
     */
    fun isLikelySelfEcho(heardRaw: String): Boolean {
        val now = System.currentTimeMillis()
        val activeTts = isSpeakingNow
        val elapsedSinceDone = if (activeTts) 0L else (now - lastSpokenEndMs)
        // Không mù quáng trả true khi activeTts == true: AlwaysOnVoiceWatcher thu ngầm lệnh ngắt lời ("Thôi", "Dừng lại", "Tắt nhạc", "Mở cam 360"...)
        // trước khi gọi ngắt TTS -> phải so khớp nội dung thực tế với lastSpokenNorm để chặn đúng giọng vang loa nhưng vẫn cho lệnh chủ xe đi qua!
        if (!activeTts && !wasInterruptedByBargeIn && elapsedSinceDone < 520L) return true
        if (lastSpokenNorm.isBlank()) return activeTts && !wasInterruptedByBargeIn
        if (!activeTts && elapsedSinceDone > 7_000L) return false

        val heardNorm = foldSimple(heardRaw)
        if (heardNorm.length < 2) return true

        // Khớp trực tiếp chuỗi con của câu Fadil vừa đọc
        if (heardNorm.length >= 5 && lastSpokenNorm.contains(heardNorm)) return true

        // Khớp các cụm đặc trưng của chính lời đáp Fadil vừa nói trong cửa sổ 7 giây
        val selfSignatures = listOf(
            "vin phat pha diu", "vinfast fadil kinh chao", "thuong lo binh an",
            "fadil nghe day", "con vo nghe day", "vo hai nghe day",
            "tra nhanh tren mang", "kiem tra that day an toan"
        )
        if (selfSignatures.any { heardNorm.contains(it) }) return true

        // Tính tỷ lệ từ nội dung trùng nhau (loại từ đệm thông dụng để câu đáp ngắn như "Ừ đi thôi / Không cần đâu" không bị chặn nhầm là tự vọng)
        val stopWords = setOf(
            "em", "anh", "chi", "toi", "minh", "co", "khong", "duoc", "roi",
            "nha", "nhe", "day", "nay", "cho", "voi", "cua", "la", "thi", "ma", "di", "oi", "da", "vang", "thoi", "dau"
        )
        val heardWords = heardNorm.split(' ').filter { it.length >= 2 }
        if (heardWords.isEmpty()) return false
        val contentHeard = heardWords.filterNot { it in stopWords }
        if (contentHeard.isEmpty()) {
            // Câu chỉ toàn từ đệm ngắn (vd: "không cần", "ừ đi thôi") -> chỉ coi là tự vọng nếu xảy ra cực sát lúc dứt loa (< 1.2s) và nằm nguyên cụm trong câu vừa đọc
            return !wasInterruptedByBargeIn && elapsedSinceDone < 1_200L && lastSpokenNorm.contains(heardNorm)
        }
        val spokenSet = lastSpokenNorm.split(' ').filter { it.length >= 2 && it !in stopWords }.toSet()
        val overlap = contentHeard.count { hw -> hw in spokenSet || spokenSet.any { sw -> isApproxEchoWord(hw, sw) } }
        val ratio = overlap.toFloat() / contentHeard.size.toFloat()
        if (wasInterruptedByBargeIn) {
            // Người dùng vừa chủ động ngắt lời kiểu Gemini Live -> chỉ chặn nếu lặp nguyên đoạn dài từ loa (>= 3 từ nội dung & >= 80%)
            return contentHeard.size >= 3 && ratio >= 0.80f
        }
        val echoRatioThresh = if (activeTts) 0.45f else 0.55f
        return (contentHeard.size >= 2 && ratio >= echoRatioThresh) ||
            (contentHeard.size == 1 && overlap == 1 && (activeTts || elapsedSinceDone < 2_200L) && heardWords.size <= 2)
    }

    private fun isApproxEchoWord(a: String, b: String): Boolean {
        if (a == b) return true
        val la = a.length
        val lb = b.length
        if (kotlin.math.abs(la - lb) > 1 || minOf(la, lb) < 4) return false
        if (la == lb) {
            var diff = 0
            for (i in 0 until la) {
                if (a[i] != b[i] && ++diff > 1) return false
            }
            return true
        }
        val shorter = if (la < lb) a else b
        val longer = if (la < lb) b else a
        var i = 0
        var j = 0
        var diff = 0
        while (i < shorter.length && j < longer.length) {
            if (shorter[i] == longer[j]) {
                i++; j++
            } else {
                if (++diff > 1) return false
                j++
            }
        }
        return true
    }

    private fun foldSimple(input: String): String {
        val lower = input.lowercase(Locale.ROOT).replace('đ', 'd')
        val decomposed = Normalizer.normalize(lower, Normalizer.Form.NFD)
        return decomposed
            .replace(REGEX_DIACRITICS, "")
            .replace(REGEX_NON_ALNUM_SPACE, " ")
            .replace(REGEX_WHITESPACE, " ")
            .trim()
    }

    private fun createTtsEngine(): TextToSpeech? {
        val hasGoogleTts = runCatching {
            appContext.packageManager.getPackageInfo("com.google.android.tts", 0)
            true
        }.getOrDefault(false)
        return if (hasGoogleTts) {
            runCatching { TextToSpeech(appContext, this, "com.google.android.tts") }.getOrNull()
                ?: runCatching { TextToSpeech(appContext, this) }.getOrNull()
        } else {
            runCatching { TextToSpeech(appContext, this) }.getOrNull()
        }
    }

    /**
     * Áp dụng ngay phong cách giọng đọc, tốc độ và cao độ từ Cài đặt (không cần khởi động lại app).
     */
    fun applyVoiceSettings() {
        val engine = tts ?: return
        if (!isTtsReady) return
        applyAudioAttributesIfNeeded(engine, selectAudioAttributesForDuckMode())
        selectVietnameseVoiceForPreset(engine, prefs.ttsVoicePreset)
        engine.setSpeechRate(prefs.ttsSpeechRate)
        engine.setPitch(prefs.ttsPitch)
    }

    @Volatile private var lockedVoice: Voice? = null
    @Volatile private var lockedVoicePreset: TtsVoicePreset? = null
    @Volatile private var lockedVoicePreferOnline: Boolean? = null
    @Volatile private var lockedExactVoiceName: String? = null

    /**
     * Đảm bảo Google TTS luôn giữ nguyên đúng 1 giọng đọc đã khóa (đúng giọng chỉ định hoặc Online/Offline theo Phong cách),
     * không nhảy loạn giữa các giọng khác nhau khi chạy xe.
     */
    private fun ensureLockedVoice(engine: TextToSpeech) {
        val desiredPreset = prefs.ttsVoicePreset
        val desiredOnline = prefs.ttsPreferOnlineVoice
        val desiredExact = prefs.ttsExactVoiceName
        val cached = lockedVoice
        if (cached != null &&
            lockedVoicePreset == desiredPreset &&
            lockedVoicePreferOnline == desiredOnline &&
            lockedExactVoiceName == desiredExact
        ) {
            val currentName = runCatching { engine.voice?.name }.getOrNull()
            if (currentName != cached.name) {
                runCatching { engine.voice = cached }
            }
            return
        }
        selectVietnameseVoiceForPreset(engine, desiredPreset)
    }

    /**
     * Tự động dò và KHÓA CỨNG duy nhất 1 giọng tiếng Việt (Online AI -network nếu bật ưu tiên Online,
     * hoặc Offline -local nếu tắt) khớp với phong cách người dùng chọn, sắp xếp cố định theo (điểm, tên giọng).
     */
    private fun selectVietnameseVoiceForPreset(engine: TextToSpeech, preset: TtsVoicePreset) {
        val voices = runCatching { engine.voices }.getOrNull()
        val viVoices = voices.orEmpty().filter { v ->
            val lang = v.locale?.language?.lowercase(Locale.ROOT) ?: ""
            lang == "vi" || v.name.lowercase(Locale.ROOT).startsWith("vi-")
        }
        if (viVoices.isEmpty()) {
            runCatching { engine.setLanguage(Locale("vi", "VN")) }
            return
        }

        val preferOnline = prefs.ttsPreferOnlineVoice
        val exactVoiceName = prefs.ttsExactVoiceName
        if (exactVoiceName.isNotBlank()) {
            val targetName = if (!preferOnline && exactVoiceName.lowercase(Locale.ROOT).contains("-network")) {
                exactVoiceName.replace("-network", "-local", ignoreCase = true)
            } else {
                exactVoiceName
            }
            val exactMatch = viVoices.firstOrNull { it.name.equals(targetName, ignoreCase = true) }
            if (exactMatch != null) {
                lockedVoice = exactMatch
                lockedVoicePreset = preset
                lockedVoicePreferOnline = preferOnline
                lockedExactVoiceName = exactVoiceName
                runCatching { engine.voice = exactMatch }
                return
            }
        }
        val onlineViVoices = viVoices.filter { v ->
            v.isNetworkConnectionRequired || v.name.lowercase(Locale.ROOT).contains("-network")
        }
        val offlineViVoices = viVoices.filter { v ->
            !v.isNetworkConnectionRequired && !v.name.lowercase(Locale.ROOT).contains("-network")
        }
        val pool = when {
            preferOnline && onlineViVoices.isNotEmpty() -> onlineViVoices
            !preferOnline && offlineViVoices.isNotEmpty() -> offlineViVoices
            else -> viVoices
        }
        val defaultVoiceName = runCatching { engine.defaultVoice?.name?.lowercase(Locale.ROOT) }.getOrNull().orEmpty()
        val defaultTargetName = if (preferOnline) {
            defaultVoiceName.replace("-local", "-network")
        } else {
            defaultVoiceName.replace("-network", "-local")
        }

        fun scoreVoice(v: Voice): Int {
            val n = v.name.lowercase(Locale.ROOT)
            val isMale = n.contains("-vid") || n.contains("-vif") || n.contains("male") || n.contains("_m_")
            val isOnline = v.isNetworkConnectionRequired || n.contains("-network")
            var score = 0
            when (preset) {
                TtsVoicePreset.ORIGINAL_DEFAULT -> {
                    if (defaultTargetName.isNotBlank() && n == defaultTargetName) score += 500
                    if (isMale) score -= 200
                    when {
                        n.contains("-gft") -> score += 300
                        n.contains("-vic") -> score += 260
                        n.contains("-vie") -> score += 240
                        n.contains("female") || n.contains("-nu") -> score += 160
                    }
                }
                TtsVoicePreset.MALE_WARM -> {
                    if (isMale) score += 350 else score -= 200
                    if (n.contains("-vid")) score += 80
                    else if (n.contains("-vif")) score += 60
                }
                TtsVoicePreset.SWEET_YOUNG -> {
                    if (isMale) score -= 1000
                    when {
                        n.contains("-vic") -> score += 320
                        n.contains("-gft") -> score += 280
                        n.contains("-vie") -> score += 210
                        n.contains("female") || n.contains("-nu") -> score += 160
                    }
                }
                TtsVoicePreset.WARM_CALM, TtsVoicePreset.NEWS_CLEAR -> {
                    if (isMale) score -= 1000
                    when {
                        n.contains("-vie") -> score += 320
                        n.contains("-gft") -> score += 270
                        n.contains("-vic") -> score += 210
                        n.contains("female") || n.contains("-nu") -> score += 160
                    }
                }
            }
            if (preferOnline && isOnline) score += 250
            else if (!preferOnline && !isOnline) score += 250
            if (v.quality >= Voice.QUALITY_HIGH) score += 60
            else if (v.quality >= Voice.QUALITY_NORMAL) score += 30
            if (v.latency <= Voice.LATENCY_NORMAL) score += 25
            return score
        }

        val best = pool.sortedWith(
            compareByDescending<Voice> { scoreVoice(it) }.thenBy { it.name }
        ).firstOrNull() ?: return
        if (scoreVoice(best) > -500) {
            lockedVoice = best
            lockedVoicePreset = preset
            lockedVoicePreferOnline = preferOnline
            lockedExactVoiceName = exactVoiceName
            runCatching { engine.voice = best }
        }
    }

    private fun handleAsyncTtsError() {
        cancelTtsStuckWatchdog()
        synchronized(pendingSegments) { pendingSegments.clear() }
        FadilMelodyHumEngine.stopSoftPoetryPad()
        isSpeakingNow = false
        lastSpokenEndMs = System.currentTimeMillis()
        onTtsSpeakingChanged?.invoke(false)
        abandonFocus()
        val retryText = lastActiveSpeechForRetry
        if (!wasInterruptedByBargeIn && ttsAsyncErrorRetryCount == 0 && !retryText.isNullOrBlank()) {
            ttsAsyncErrorRetryCount = 1
            pendingRetrySpeech = retryText
            mainHandler.postDelayed({ reinitTtsEngine() }, 250L)
        }
    }

    private fun reinitTtsEngine() {
        isTtsReady = false
        lastAppliedAudioAttrs = null
        lockedVoice = null
        lockedVoicePreset = null
        lockedVoicePreferOnline = null
        runCatching { tts?.stop(); tts?.shutdown() }
        tts = createTtsEngine()
    }

    fun stopSpeakingByBargeIn() {
        wasInterruptedByBargeIn = true
        stopSpeaking()
    }

    private fun finishCurrentSpeechSegment() {
        val hasNext = synchronized(pendingSegments) { pendingSegments.isNotEmpty() }
        if (hasNext) {
            mainHandler.post { speakNextSegment(TextToSpeech.QUEUE_FLUSH) }
            return
        }
        cancelTtsStuckWatchdog()
        FadilMelodyHumEngine.stopSoftPoetryPad()
        isSpeakingNow = false
        lastActiveSpeechForRetry = null
        ttsAsyncErrorRetryCount = 0
        lastSpokenEndMs = System.currentTimeMillis()
        onTtsSpeakingChanged?.invoke(false)
        abandonFocus()
    }

    private fun handleSynthFallbackError(utteranceId: String) {
        val task = synthTaskMap.remove(utteranceId)
        task?.let { runCatching { it.file.delete() } }
        if (task == null || wasInterruptedByBargeIn || task.session != speechSessionSeq.get()) return
        val params = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f) }
        val fbUid = "PROSE_FB_${task.session}_${UUID.randomUUID().toString().take(6)}"
        if (task.isLast) finalUtteranceId = fbUid
        acquireFocusAndDuckMusic()
        val res = runCatching { tts?.speak(task.fallbackText, TextToSpeech.QUEUE_ADD, params, fbUid) }.getOrNull() ?: TextToSpeech.ERROR
        if (res != TextToSpeech.SUCCESS) {
            handleAsyncTtsError()
        }
    }

    private fun playSynthesizedWavDirect(task: SynthTask) {
        var track: AudioTrack? = null
        try {
            if (wasInterruptedByBargeIn || task.session != speechSessionSeq.get()) return
            if (!task.file.exists() || task.file.length() < 44L) {
                if (task.isLast && task.session == speechSessionSeq.get() && !wasInterruptedByBargeIn) {
                    mainHandler.post { finishCurrentSpeechSegment() }
                }
                return
            }
            val wav = task.file.readBytes()
            if (wav.size < 44) return

            // Đọc header RIFF WAV (hỗ trợ mọi định dạng 16-bit PCM từ Google TTS: 16kHz / 22.05kHz / 24kHz / 48kHz)
            val bb = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
            var sampleRate = 22050
            var channels = 1
            var dataOffset = 44
            var dataSize = (wav.size - 44).coerceAtLeast(0)
            var pos = 12
            while (pos + 8 <= wav.size) {
                val chunkId = String(wav, pos, 4, Charsets.US_ASCII)
                val chunkSize = bb.getInt(pos + 4).coerceAtLeast(0)
                val bodyStart = pos + 8
                if (chunkId == "fmt " && bodyStart + 16 <= wav.size) {
                    channels = bb.getShort(bodyStart + 2).toInt().coerceIn(1, 2)
                    sampleRate = bb.getInt(bodyStart + 4).coerceIn(8000, 48000)
                } else if (chunkId == "data") {
                    dataOffset = bodyStart
                    dataSize = chunkSize.coerceAtMost((wav.size - bodyStart).coerceAtLeast(0))
                    break
                }
                pos = bodyStart + chunkSize + (chunkSize and 1)
            }
            if (dataSize < 2) {
                if (task.isLast && task.session == speechSessionSeq.get() && !wasInterruptedByBargeIn) {
                    mainHandler.post { finishCurrentSpeechSegment() }
                }
                return
            }

            // Nếu đầu OXPRO bị kẹt MODE_IN_COMMUNICATION sau khi SpeechRecognizer đóng (không có cuộc gọi BT) -> trả về MODE_NORMAL để loa phát bình thường
            runCatching {
                val curMode = audioManager.mode
                @Suppress("DEPRECATION")
                val scoOn = audioManager.isBluetoothScoOn
                if (curMode == AudioManager.MODE_IN_COMMUNICATION && !scoOn) {
                    audioManager.mode = AudioManager.MODE_NORMAL
                }
            }
            // Luôn xin lại AudioFocus ĐỒNG BỘ kênh Navi Mix ngay sát lúc mở AudioTrack (không bao giờ bỏ qua dù nhạc vừa bật lại sau PTT!)
            acquireFocusAndDuckMusic(forceReacquire = true)

            val channelMask = if (channels >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
            val minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
                .coerceAtLeast(4096)
            val attrs = selectAudioAttributesForDuckMode()
            val builtTrack = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(channelMask)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()

            if (builtTrack.state != AudioTrack.STATE_INITIALIZED) {
                runCatching { builtTrack.release() }
                handleSynthFallbackError("DIRECT_INIT_FAIL")
                return
            }

            var loudnessEnhancer: android.media.audiofx.LoudnessEnhancer? = null
            try {
                track = builtTrack
                activeSpeechTrack = builtTrack
                isPcmSpeechPlaying = true
                runCatching { builtTrack.setVolume(AudioTrack.getMaxVolume()) }
                runCatching {
                    loudnessEnhancer = android.media.audiofx.LoudnessEnhancer(builtTrack.audioSessionId).apply {
                        setTargetGain(450) // +4.5 dB DSP boost đồng bộ độ to với VietMap Live trên OXPRO X360
                        enabled = true
                    }
                }
                builtTrack.play()

                // 1. Mồi mở cổng DSP Navi Mix trên đầu OXPRO X360 (140ms dither siêu nhỏ ±4, tai không nghe thấy nhưng mở van loa 100% trước âm tiết đầu tiên)
                if (task.isFirst && !wasInterruptedByBargeIn && task.session == speechSessionSeq.get()) {
                    val leadSamples = (sampleRate * channels * 140) / 1000
                    val leadBuf = ShortArray(leadSamples) { i -> if ((i and 1) == 0) 4.toShort() else (-4).toShort() }
                    builtTrack.write(leadBuf, 0, leadBuf.size)
                }

                // 2. Đo RMS thực tế của giọng Google TTS (vốn khá nhỏ ~ -16 dBFS) -> tự động chuẩn hóa lên chuẩn phòng thu (~ -8.4 dBFS ngang VietMap Live) + soft-knee limiter chống rè!
                val endPos = dataOffset + (dataSize and 1.inv())
                var sumSq = 0.0
                var activeCount = 0
                var scanPos = dataOffset
                while (scanPos + 1 < endPos) {
                    val lo = wav[scanPos].toInt() and 0xFF
                    val hi = wav[scanPos + 1].toInt()
                    val s = (hi shl 8) or lo
                    if (kotlin.math.abs(s) >= 320) {
                        val norm = s / 32768.0
                        sumSq += norm * norm
                        activeCount++
                    }
                    scanPos += 2
                }
                val activeRms = if (activeCount > 32) kotlin.math.sqrt(sumSq / activeCount).toFloat() else 0.14f
                val adaptiveGain = (0.38f / activeRms.coerceAtLeast(0.05f)).coerceIn(2.2f, 4.2f)

                val frameSamples = ((sampleRate * channels) / 50).coerceAtLeast(256) // ~20ms mỗi khung để cắt tức thì khi barge-in
                val pcmBuf = ShortArray(frameSamples)
                var bytePos = dataOffset
                while (bytePos < endPos && !wasInterruptedByBargeIn && task.session == speechSessionSeq.get()) {
                    val samplesToRead = ((endPos - bytePos) / 2).coerceAtMost(frameSamples)
                    for (i in 0 until samplesToRead) {
                        val lo = wav[bytePos].toInt() and 0xFF
                        val hi = wav[bytePos + 1].toInt()
                        val raw = (hi shl 8) or lo
                        val scaled = (raw / 32768f) * adaptiveGain
                        val absVal = kotlin.math.abs(scaled)
                        val limited = if (absVal <= 0.78f) {
                            scaled
                        } else {
                            val knee = 0.78f + 0.20f * kotlin.math.tanh(((absVal - 0.78f) / 0.20f).toDouble()).toFloat()
                            if (scaled >= 0f) knee else -knee
                        }
                        pcmBuf[i] = (limited * 32767f).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                        bytePos += 2
                    }
                    val written = builtTrack.write(pcmBuf, 0, samplesToRead)
                    if (written < 0) break
                }

                // 3. Đệm đuôi 120ms im lặng ở đoạn cuối để không bao giờ cụt âm tiết cuối cùng
                if (task.isLast && !wasInterruptedByBargeIn && task.session == speechSessionSeq.get()) {
                    val tailSamples = (sampleRate * channels * 120) / 1000
                    val tailBuf = ShortArray(tailSamples)
                    builtTrack.write(tailBuf, 0, tailBuf.size)
                }
            } finally {
                runCatching { loudnessEnhancer?.release() }
            }
        } catch (_: Throwable) {
            // Bỏ qua lỗi ngắt giữa chừng khi bị stop/barge-in
        } finally {
            runCatching { task.file.delete() }
            isPcmSpeechPlaying = false
            val trk = track
            if (activeSpeechTrack === trk) activeSpeechTrack = null
            if (trk != null) {
                runCatching { trk.stop() }
                runCatching { trk.release() }
            }
            if (task.isLast && !wasInterruptedByBargeIn && task.session == speechSessionSeq.get()) {
                mainHandler.post { finishCurrentSpeechSegment() }
            }
        }
    }

    fun stopSpeaking() {
        speechSessionSeq.incrementAndGet()
        cancelPendingPrimer()
        releasePrimerTrack()
        stopActivePcmSpeech()
        cancelTtsStuckWatchdog()
        synchronized(pendingSegments) { pendingSegments.clear() }
        FadilMelodyHumEngine.stopSoftPoetryPad()
        isSpeakingNow = false
        lastSpokenEndMs = System.currentTimeMillis()
        runCatching { tts?.stop() }
        onTtsSpeakingChanged?.invoke(false)
        abandonFocus()
    }

    fun resetStates() {
        ectAlertState = AlertLevel.NORMAL
        voltRunningLowActive = false
        voltOverActive = false
        voltAccLowActive = false
        lowVoltConsecutiveHits = 0
        highRpmHits = 0
        greetingSpokenThisTrip = false
        startupVitalsAnnouncedThisTrip = false
        engineRunningStartMs = 0L
        rolloffReminderSpokenThisTrip = false
        handbrakeDragStartMs = 0L
        handbrakeWarnedThisTrip = false
        accOnlyStartMs = 0L
        accDrainWarnedThisSession = false
        hadObdThisTrip = false
        obdLostStartMs = 0L
        obdDisconnectWarnedThisTrip = false
        crankingWarnedThisTrip = false
        thermostatWarnedThisTrip = false
        fanFailStartMs = 0L
        fuelTrimAbnormalHits = 0
        cvtSlipStartMs = 0L
        hotCabinRemindedThisTrip = false
        coldFogRemindedThisTrip = false
        lastFreshAirWarnMs = 0L
    }

    private fun applyAudioAttributesIfNeeded(engine: TextToSpeech?, desired: AudioAttributes) {
        if (engine == null) return
        if (lastAppliedAudioAttrs === desired) return
        if (runCatching { engine.setAudioAttributes(desired) }.isSuccess) {
            lastAppliedAudioAttrs = desired
        }
    }

    private fun isNavAudioChannelMuted(): Boolean {
        return runCatching {
            val ringVol = audioManager.getStreamVolume(AudioManager.STREAM_RING)
            val musicVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            val navVol = audioManager.getStreamVolume(AudioManager.STREAM_NOTIFICATION)
            // Nếu cả kênh thông báo & chuông đều về 0 trong khi Media đang mở -> tránh mất tiếng kênh Navi Mix
            navVol == 0 && ringVol == 0 && musicVol > 0
        }.getOrDefault(false)
    }

    private val delayedAbandonFocusRunnable = Runnable {
        synchronized(duckLock) {
            if (!isSpeakingNow) {
                releaseFocusAndRestoreLocked()
            }
        }
        if (!isSpeakingNow) {
            SmoothMusicDuckController.onTtsFinished()
        }
    }

    private fun selectAudioAttributesForDuckMode(): AudioAttributes {
        // Chuẩn đầu ra dẫn đường giống VietMap Live trên đầu OXPRO X360 (FYT UIS7862):
        // Luôn đi thẳng kênh DSP Navi Mix (USAGE_ASSISTANCE_NAVIGATION_GUIDANCE + CONTENT_TYPE_SPEECH)
        // để giọng nói tách bạch khỏi EQ bass nhạc, trong rõ trên loa trước và trộn mượt với Radio/BT/YouTube/Zing.
        return audioAttrsNavGuide
    }

    private fun acquireFocusAndDuckMusic(forceReacquire: Boolean = false) {
        mainHandler.removeCallbacks(delayedAbandonFocusRunnable)
        applyAudioAttributesIfNeeded(tts, selectAudioAttributesForDuckMode())
        val duckOn = prefs.ttsDuckMusicEnabled
        val pct = prefs.ttsDuckMusicPercent.coerceIn(0, 100)

        // 1. Nếu nhạc ẩn nội bộ đang chạy và bật hạ nhạc -> hạ êm trực tiếp trên player nội bộ
        val internalPlaying = com.fadil.obdhud.assistant.FrozenZingHiddenPlayer.isActiveOrPlaying() ||
            com.fadil.obdhud.assistant.HiddenMusicPlayer.isActiveOrPlaying()
        if (internalPlaying && duckOn && pct < 100) {
            val duckFactor = (pct / 100f).coerceIn(0.0f, 1.0f)
            com.fadil.obdhud.assistant.FrozenZingHiddenPlayer.setTtsDuckVolume(duckFactor)
            com.fadil.obdhud.assistant.HiddenMusicPlayer.setTtsDuckVolume(duckFactor)
        }

        // 2. Luôn xin AudioFocus kênh dẫn đường (AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK giống VietMap Live)
        // Khi forceReacquire = true (ngay trước AudioTrack.play()), LUÔN gọi lại requestAudioFocus
        // để giành lại quyền loa chắc chắn sau khi SpeechRecognizer/nhạc vừa giằng AudioFocus trên OXPRO!
        val desiredReq = if (duckOn && pct == 0) focusRequestTransientPause else focusRequestTransientDuck
        val prevReq: AudioFocusRequest?
        val needRequest: Boolean
        synchronized(duckLock) {
            needRequest = forceReacquire || activeFocusRequest !== desiredReq
            prevReq = if (activeFocusRequest !== desiredReq) activeFocusRequest else null
            activeFocusRequest = desiredReq
            isMusicDuckedNow = duckOn && pct < 100
        }
        if (needRequest) {
            prevReq?.let { old -> runCatching { audioManager.abandonAudioFocusRequest(old) } }
            runCatching { audioManager.requestAudioFocus(desiredReq) }
        }
    }

    private fun restoreVolumesLocked() {
        com.fadil.obdhud.assistant.FrozenZingHiddenPlayer.setTtsDuckVolume(null)
        com.fadil.obdhud.assistant.HiddenMusicPlayer.setTtsDuckVolume(null)
        if (savedPreDuckMusicVol >= 0) {
            val curNow = runCatching { audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(-1)
            if (duckedTargetMusicVol < 0 || curNow < 0 || kotlin.math.abs(curNow - duckedTargetMusicVol) <= 1) {
                runCatching { audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, savedPreDuckMusicVol, 0) }
            }
            savedPreDuckMusicVol = -1
            duckedTargetMusicVol = -1
        }
    }

    private fun releaseFocusAndRestoreLocked() {
        val req = activeFocusRequest
        activeFocusRequest = null
        if (req != null) {
            runCatching {
                dspPrimerExecutor.execute { runCatching { audioManager.abandonAudioFocusRequest(req) } }
            }
        }
        restoreVolumesLocked()
        isMusicDuckedNow = false
    }

    private fun abandonFocus(immediate: Boolean = false) {
        mainHandler.removeCallbacks(delayedAbandonFocusRunnable)
        if (immediate) {
            synchronized(duckLock) {
                releaseFocusAndRestoreLocked()
            }
            SmoothMusicDuckController.onTtsFinished()
        } else {
            // Giữ kênh Navi Mix thêm 280ms sau âm tiết cuối giống VietMap Live để không cụt đuôi tiếng & trả nhạc êm hơn
            mainHandler.postDelayed(delayedAbandonFocusRunnable, 280L)
        }
    }

    fun shutdown() {
        speechSessionSeq.incrementAndGet()
        cancelPendingPrimer()
        releasePrimerTrack()
        stopActivePcmSpeech()
        cancelTtsStuckWatchdog()
        deferredAfterNav = null
        onTtsSpeakingChanged = null
        synchronized(pendingSegments) { pendingSegments.clear() }
        mainHandler.removeCallbacks(delayedAbandonFocusRunnable)
        abandonFocus(immediate = true)
        mainHandler.removeCallbacksAndMessages(null)
        FadilMelodyHumEngine.stopSoftPoetryPad()
        isSpeakingNow = false
        runCatching { audioManager.unregisterAudioPlaybackCallback(navPlaybackCallback) }
        runCatching { dspPrimerExecutor.shutdownNow() }
        runCatching { pcmSpeechExecutor.shutdownNow() }
        abandonFocus()
        runCatching {
            tts?.stop()
            tts?.shutdown()
        }
        tts = null
    }

    companion object {
        @Volatile var isAnyTtsSpeaking: Boolean = false
        @Volatile var lastMicReleasedMs: Long = 0L

        fun notifyMicReleased() {
            lastMicReleasedMs = System.currentTimeMillis()
        }
        private val REGEX_WHITESPACE = Regex("""\s+""")
        private val REGEX_DIACRITICS = Regex("""\p{InCombiningDiacriticalMarks}+""")
        private val REGEX_NON_ALNUM_SPACE = Regex("""[^a-z0-9\s]""")
        private val REGEX_SENTENCE_SPLIT = Regex("""(?<=[.!?])\s+""")
        private val REGEX_POETRY_PUNCT_DASH = Regex("""[,.!?;:()"“”'—–\-]+""")
        private val REGEX_POETRY_PUNCT = Regex("""[,.!?;:()"“”']+""")
        private val REGEX_TECH_LINE = Regex("""\d+\s*(km/h|°c|rpm|%|vôn|v\b|mm|bar|lit|lít|nghìn|triệu|đồng)|https?://|p0\d{3}""")
        private val REGEX_NON_AZ = Regex("[^a-z]")
        private val REGEX_VOWEL_TAIL = Regex("""[aeiouy]+[a-z]*$""")
        private val REGEX_SOFT_PAUSE = Regex("""(?i)(?<![\p{L}\p{N}])(ơi|nha|nhé|nè)(?![\p{L}\p{N}])\s+(?![,\.!\?])""")
        private val REGEX_MULTI_COMMA = Regex("""\s*,\s*,+""")
        private val REGEX_DIGITS_RUN = Regex("""\d+(?:[.,]\d+)?""")

        private val TTS_NORMALIZE_RULES: List<Pair<Regex, String>> = listOf(
            Regex("""[*`#_~]+""") to " ",
            Regex("""\b(\d+)\.(\d{1,2})\b""") to "$1 phẩy $2",
            Regex("""(?i)\b(usd)\b""") to "đô la Mỹ",
            Regex("""(?i)\b(eur)\b""") to "ơ rô",
            Regex("""(?i)\b(jpy)\b""") to "yên Nhật",
            Regex("""(?i)\b(btc)\b""") to "bít coi",
            Regex("""(?i)\b(eth)\b""") to "ê thê ri um",
            Regex("""(?i)(?<![\p{L}\p{N}])(vn[dđ])(?![\p{L}\p{N}])""") to "đồng",
            Regex("""(?i)°\s*c\b""") to " độ xê",
            Regex("""(?i)vin\s*fast\s+fadil""") to "Vin phát Pha điu",
            Regex("""(?i)\bfadil\b""") to "Pha điu",
            Regex("""(?i)\bvin\s*fast\b""") to "Vin phát",
            Regex("""(?i)\boxpro\b""") to "Ốc prô",
            Regex("""(?i)\bvgate\s+icar\s+pro\b""") to "Vi gết ai ca prô",
            Regex("""(?i)\bvgate\b""") to "Vi gết",
            Regex("""(?i)\bobd2\b""") to "ô bê đê hai",
            Regex("""(?i)\bobd\b""") to "ô bê đê",
            Regex("""(?i)\bcvt7\b""") to "xê vê tê bảy",
            Regex("""(?i)\bcvt\b""") to "xê vê tê",
            Regex("""(?i)\bron\s*95\b""") to "rôn chín lăm",
            Regex("""(?i)\bron\s*92\b""") to "rôn chín hai",
            Regex("""(?i)\b5w-?30\b""") to "năm vê kép ba mươi",
            Regex("""(?i)\bdexos\s*1\b""") to "đếch xốt một",
            Regex("""(?i)\bdex-?cool\b""") to "đếch cun",
            Regex("""(?i)\bdin45\b""") to "đin bốn lăm",
            Regex("""(?i)\b12v-45ah\b""") to "mười hai vôn bốn lăm am pe giờ",
            Regex("""(?i)\bns-?3\b""") to "en ét ba",
            Regex("""(?i)\becu\b""") to "e xê u",
            Regex("""(?i)\bstft\b""") to "ép tê ép tê",
            Regex("""(?i)\bltft\b""") to "en tê ép tê",
            Regex("""(?i)\bfuel\s*trim\b""") to "hòa khí",
            Regex("""(?i)\bpid\s*012f\b""") to "cảm biến phao xăng",
            Regex("""(?i)\bkm/h\b""") to "ki lô mét trên giờ"
        )
    }
}
