package com.fadil.obdhud.ui

import com.fadil.obdhud.R

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import android.media.projection.MediaProjectionManager
import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.SeekBar
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.fadil.obdhud.BuildConfig
import com.fadil.obdhud.assistant.AlwaysOnVoiceWatcher
import com.fadil.obdhud.assistant.GeminiWebViewActivity
import com.fadil.obdhud.assistant.LocalVoiceCommandRouter
import com.fadil.obdhud.assistant.VoiceConversationCoordinator
import com.fadil.obdhud.data.PrefsManager
import com.fadil.obdhud.data.TtsVoicePreset
import com.fadil.obdhud.databinding.ActivityFeatureLabBinding
import com.fadil.obdhud.diagnostics.RuntimeHealthMonitor
import com.fadil.obdhud.service.ObdForegroundService
import com.fadil.obdhud.service.OxproAccessibilityService
import com.fadil.obdhud.service.OxproNotificationListenerService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Tab Lab Test chuyên dụng cho đầu OXPRO X360:
 * Gộp đầy đủ toàn bộ tùy chọn (5 cách Zing MP3, 4 mức Mic, 4 nguồn Mic, DPDFNet, DSP/AGC2,
 * Khử vọng 2 kênh AEC, Thời gian chờ dứt câu, Hạ nhạc Ducking %, Bản đồ ưu tiên, Giọng TTS),
 * chạy thử trực tiếp, đánh dấu ✅/❌ và gửi 1 chạm toàn bộ kết quả về luồng Gemini.
 */
class FeatureLabActivity : AppCompatActivity() {

    private lateinit var binding: ActivityFeatureLabBinding
    private lateinit var prefs: PrefsManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val logLines = mutableListOf<String>()
    private val ratings = linkedMapOf<String, String>()
    private data class MusicCancelPreset(
        val id: Int,
        val shortName: String,
        val dpdf: Boolean,
        val dsp: Boolean,
        val aec2ch: Boolean,
        val audioSource: Int = 0,     // 0=Auto, 1=VOICE_RECOGNITION, 2=VOICE_COMMUNICATION (HW AEC), 3=MIC
        val sensitivityPct: Int = 120,
        val micPreset: Int = 0        // 0=Mức1 chuẩn, 1=Mức2 siêu nhạy, 2=Mức3 chống ồn xe chạy
    )

    private data class MusicCancelResult(
        val preset: MusicCancelPreset,
        val avgRms: Int,
        val peakRms: Int,
        val silentFalseWakePct: Int,
        val silentLeakedCount: Int,
        val speakDetectPct: Int,
        val speakHeardTexts: List<String>,
        val dropsCount: Int,
        val frames: Int
    ) {
        val heardUser: Boolean get() = speakHeardTexts.isNotEmpty()
    }

    private val musicCancelPresets = listOf(
        MusicCancelPreset(0, "CĐ1: Gọn nhẹ (Auto 120%)", dpdf = false, dsp = false, aec2ch = false, audioSource = 0, sensitivityPct = 120, micPreset = 0),
        MusicCancelPreset(1, "CĐ2: DPDFNet ĐỘC LẬP (tắt DSP, 150%)", dpdf = true, dsp = false, aec2ch = false, audioSource = 1, sensitivityPct = 150, micPreset = 0),
        MusicCancelPreset(2, "CĐ3: AEC Phần cứng (VOICE_COMM + GTCRN 140%)", dpdf = false, dsp = false, aec2ch = false, audioSource = 2, sensitivityPct = 140, micPreset = 0),
        MusicCancelPreset(3, "CĐ4: AEC Phần cứng (VOICE_COMM + DPDFNet 160%)", dpdf = true, dsp = false, aec2ch = false, audioSource = 2, sensitivityPct = 160, micPreset = 0),
        MusicCancelPreset(4, "CĐ5: AEC Phần cứng + Nhạy cao 200% + DPDFNet", dpdf = true, dsp = false, aec2ch = false, audioSource = 2, sensitivityPct = 200, micPreset = 1),
        MusicCancelPreset(5, "CĐ6: MIC thô + DPDFNet (tắt DSP, 180%)", dpdf = true, dsp = false, aec2ch = false, audioSource = 3, sensitivityPct = 180, micPreset = 0),
        MusicCancelPreset(6, "CĐ7: Chống ồn cao (Mức 3) + GTCRN 180%", dpdf = false, dsp = false, aec2ch = false, audioSource = 1, sensitivityPct = 180, micPreset = 2),
        MusicCancelPreset(7, "CĐ8: AEC Phần cứng + Siêu nhạy (Mức 2) 170%", dpdf = false, dsp = false, aec2ch = false, audioSource = 2, sensitivityPct = 170, micPreset = 1),
        MusicCancelPreset(8, "CĐ9: HƯỚNG 1 THẬT (AudioPlaybackCapture AEC + GTCRN 150%)", dpdf = false, dsp = false, aec2ch = true, audioSource = 1, sensitivityPct = 150, micPreset = 0),
        MusicCancelPreset(9, "CĐ10: HƯỚNG 1 THẬT (AudioPlaybackCapture AEC + DPDFNet 160%)", dpdf = true, dsp = false, aec2ch = true, audioSource = 1, sensitivityPct = 160, micPreset = 0)
    )

    private val musicCancelModeLabels = listOf(
        "CĐ1 (11s): Gọn nhẹ gốc (Silero + GTCRN, 120%)",
        "CĐ2 (11s - MỚI): DPDFNet ĐỘC LẬP (tắt DSP, 150%)",
        "CĐ3 (11s - MỚI): AEC Phần cứng VOICE_COMM + GTCRN (140%)",
        "CĐ4 (11s - MỚI): AEC Phần cứng VOICE_COMM + DPDFNet (160%)",
        "CĐ5 (11s - MỚI): AEC Phần cứng + Nhạy cao 200% + DPDFNet",
        "CĐ6 (11s - MỚI): MIC thô + DPDFNet (tắt DSP, 180%)",
        "CĐ7 (11s - MỚI): Chống ồn cao (Mức 3) + GTCRN (180%)",
        "CĐ8 (11s - MỚI): AEC Phần cứng + Siêu nhạy (Mức 2, 170%)",
        "🔥 CĐ9 (HƯỚNG 1 THẬT): AudioPlaybackCapture AEC 2 kênh + GTCRN (150%)",
        "🔥 CĐ10 (HƯỚNG 1 THẬT): AudioPlaybackCapture AEC 2 kênh + DPDFNet (160%)",
        "⚡ So sánh NHANH 2 mức Hướng 1 (CĐ9 + CĐ10 — ~24s)",
        "⚡ So sánh TOÀN BỘ 10 chế độ (~120s)"
    )

    private var isMicTesting = false
    private var isMusicCancelTesting = false
    private var musicCancelStepRunnable: Runnable? = null
    private var musicCancelQueue = ArrayDeque<MusicCancelPreset>()
    private var musicCancelActivePreset: MusicCancelPreset? = null
    private var musicCancelResults = mutableListOf<MusicCancelResult>()
    private var musicCancelIsAutoSuite = false
    private var musicCancelSavedDpdf = false
    private var musicCancelSavedDsp = false
    private var musicCancelSavedAec = false
    private var musicCancelSavedAudioSrc = 0
    private var musicCancelSavedSens = 120
    private var musicCancelSavedMicPreset = 0
    private var pendingMusicCancelTestAfterAecGrant = false

    private val labMusicAecProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK && res.data != null) {
            prefs.twoChannelMusicAecEnabled = true
            isBindingUi = true
            binding.cbLabTwoChAec.isChecked = true
            isBindingUi = false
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
            appendLog("✅ Đã cấp quyền AudioPlaybackCapture (MediaProjection) -> đang nối luồng nhạc tham chiếu...")
            mainHandler.postDelayed({
                appendLog("📡 Trạng thái AEC 2 kênh: ${ObdForegroundService.getMusicAecStatusSummary()}")
                if (pendingMusicCancelTestAfterAecGrant) {
                    pendingMusicCancelTestAfterAecGrant = false
                    startMusicCancelTest()
                }
            }, 1_400L)
        } else {
            pendingMusicCancelTestAfterAecGrant = false
            prefs.twoChannelMusicAecEnabled = false
            isBindingUi = true
            binding.cbLabTwoChAec.isChecked = ObdForegroundService.isMusicAecCaptureActive
            isBindingUi = false
            appendLog("❌ Chưa cấp quyền MediaProjection -> không thể chạy AEC 2 kênh (AudioPlaybackCapture).")
        }
    }

    private fun requestMusicAecMediaProjection(startTestAfterGrant: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            appendLog("❌ Đầu xe đang dưới Android 10 (API ${Build.VERSION.SDK_INT}) -> không hỗ trợ AudioPlaybackCapture.")
            return
        }
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (mpm == null) {
            appendLog("❌ Hệ thống không có MediaProjectionManager.")
            return
        }
        pendingMusicCancelTestAfterAecGrant = startTestAfterGrant
        runCatching {
            labMusicAecProjectionLauncher.launch(mpm.createScreenCaptureIntent())
        }.onFailure {
            pendingMusicCancelTestAfterAecGrant = false
            appendLog("❌ Lỗi mở hộp thoại xin quyền MediaProjection: ${it.message}")
        }
    }
    private var musicCancelInSpeakPhase = false
    private var musicCancelFrames = 0
    private var musicCancelSpeechFrames = 0
    private var musicCancelSpeakFrames = 0
    private var musicCancelSpeakDetectFrames = 0
    private var musicCancelRmsSum = 0.0
    private var musicCancelRmsPeak = 0.0
    private var musicCancelSilentLeaks = mutableListOf<String>()
    private var musicCancelSpeakHeard = mutableListOf<String>()
    private var musicCancelDrops = 0
    private var musicCancelWasMusicPlaying = false
    private var isBindingUi = false
    private val overlayRefreshRunnable = Runnable {
        runCatching {
            startService(Intent(this, ObdForegroundService::class.java).setAction(ObdForegroundService.ACTION_REFRESH_OVERLAY))
        }
    }

    private val zingModeLabels = listOf(
        "Cách 1 (NGUYÊN BẢN v3.55.83 - ẨN 100%): HiddenMusicPlayer gốc (Range 256KB + Zing/VR/IOS/ANDROID)",
        "Cách 2 (Từ Cách 1 - Range 512KB + Retry5x): Giữ nguyên nguồn .83, tăng đệm 512KB + giữ AudioFocus",
        "Cách 3 (Từ Cách 1 - Luồng HTTP liên tục): Giữ nguyên nguồn .83, mở 1 kết nối dài chống cắt giữa bài",
        "Cách 4 (Từ Cách 1 - Tải đệm Cache cục bộ): Giữ nguyên nguồn .83, tải trọn bài về máy rồi phát cục bộ",
        "Cách 5 (Từ Cách 1 - Nguồn 2026 HLS/512KB): Ẩn 100% dùng WEB_SAFARI HLS + EMBED/TVHTML5 + 512KB",
        "Cách 6 (Từ Cách 1 - MediaPlayer trực tiếp): Bỏ MediaDataSource trung gian, phát thẳng URL + Header",
        "Cách 7 (Kết hợp 3+4 - Vừa phát vừa Cache): Ra tiếng ngay như Cách 3, tải ngầm trọn bài về máy như Cách 4"
    )

    private val micPresetLabels = listOf(
        "Mức 1 (Chuẩn v3.55.10): Silero VAD + GTCRN gọn nhẹ",
        "Mức 2 (Siêu nhạy xe yên tĩnh): Hạ ngưỡng cho mic lỗ kim OXPRO",
        "Mức 3 (Chống ồn cao tốc / nhạc to): Nâng ngưỡng chặn tạp âm",
        "Mức 4 (Chỉ bấm nút / Vô-lăng): Tắt rảnh tay"
    )

    private val micSourceLabels = listOf(
        "Tự động (xoay 3 nguồn)",
        "VOICE_RECOGNITION",
        "VOICE_COMMUNICATION",
        "MIC thô"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityFeatureLabBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = PrefsManager(this)

        loadSavedRatings()
        val savedLogs = prefs.labLogHistory.trim()
        if (savedLogs.isNotBlank()) {
            logLines.clear()
            logLines.addAll(savedLogs.lines().takeLast(80))
        }
        bindInitialState()
        bindListeners()
        VoiceConversationCoordinator.onDropLogged = { reason, spoken ->
            mainHandler.post {
                if (isMusicCancelTesting) musicCancelDrops++
                appendLog("🚫 BỊ CHẶN ($reason): “$spoken”")
            }
        }
        appendLog("Mở Lab Test (v${BuildConfig.VERSION_NAME}). Zing=${zingModeLabels.getOrElse(prefs.zingPlayMode) { "?" }} | Mic=${micPresetLabels.getOrElse(prefs.micPresetMode) { "?" }}")
    }

    private fun refreshAccessibilityWarningBanner() {
        val accOn = com.fadil.obdhud.service.OxproAccessibilityService.instance != null
        binding.btnLabEnableAccessibility.visibility = if (accOn) android.view.View.GONE else android.view.View.VISIBLE
    }

    override fun onResume() {
        super.onResume()
        refreshAccessibilityWarningBanner()
        val savedLogs = prefs.labLogHistory.trim()
        if (savedLogs.isNotBlank()) {
            val latest = savedLogs.lines().takeLast(80)
            if (latest != logLines) {
                logLines.clear()
                logLines.addAll(latest)
                binding.tvLabLog.text = logLines.joinToString("\n")
                binding.svLabLog.post { binding.svLabLog.fullScroll(android.view.View.FOCUS_DOWN) }
            }
        }
    }

    override fun onDestroy() {
        VoiceConversationCoordinator.onDropLogged = null
        mainHandler.removeCallbacksAndMessages(null)
        finishMusicCancelTest(cancelled = true)
        stopLiveMicTest()
        super.onDestroy()
    }

    private fun loadSavedRatings() {
        ratings.clear()
        val raw = prefs.labFeatureRatings.trim()
        if (raw.isNotBlank()) {
            raw.lines().forEach { line ->
                val idx = line.indexOf('=')
                if (idx > 0) {
                    ratings[line.substring(0, idx).trim()] = line.substring(idx + 1).trim()
                }
            }
        }
    }

    private fun saveRatings() {
        prefs.labFeatureRatings = ratings.entries.joinToString("\n") { "${it.key}=${it.value}" }
    }

    private fun bindInitialState() {
        isBindingUi = true
        try {
        when (prefs.zingPlayMode) {
            0 -> binding.rbZingMode0.isChecked = true
            1 -> binding.rbZingMode1.isChecked = true
            2 -> binding.rbZingMode2.isChecked = true
            3 -> binding.rbZingMode3.isChecked = true
            4 -> binding.rbZingMode4.isChecked = true
            5 -> binding.rbZingMode5.isChecked = true
            6 -> binding.rbZingMode6.isChecked = true
            7 -> binding.rbZingMode7.isChecked = true
            8 -> binding.rbZingMode8.isChecked = true
            9 -> binding.rbZingMode9.isChecked = true
            else -> binding.rbZingMode0.isChecked = true
        }
        when (prefs.micPresetMode) {
            0 -> binding.rbMicPreset0.isChecked = true
            1 -> binding.rbMicPreset1.isChecked = true
            2 -> binding.rbMicPreset2.isChecked = true
            3 -> binding.rbMicPreset3.isChecked = true
            else -> binding.rbMicPreset0.isChecked = true
        }
        when (prefs.micAudioSourceOverride) {
            0 -> binding.rbMicSrc0.isChecked = true
            1 -> binding.rbMicSrc1.isChecked = true
            2 -> binding.rbMicSrc2.isChecked = true
            3 -> binding.rbMicSrc3.isChecked = true
            else -> binding.rbMicSrc0.isChecked = true
        }
        val sens = prefs.micSensitivityPercent.coerceIn(50, 300)
        binding.sbLabMicSens.progress = sens - 50
        binding.tvLabMicSens.text = "Độ nhạy Mic: $sens%"

        val endMs = prefs.labEndOfSpeechMs.coerceIn(400, 2000)
        binding.sbLabEndSilence.progress = ((endMs - 400) / 10).coerceIn(0, 160)
        binding.tvLabEndSilence.text = "Chờ dứt câu: ${endMs}ms"

        binding.cbLabSteeringPttOnly.isChecked = prefs.steeringWheelPttOnlyEnabled
        binding.cbLabInterceptKiki.isChecked = prefs.interceptKikiOnSteeringEnabled
        binding.cbLabAlwaysOn.isChecked = prefs.alwaysOnVoiceEnabled && !prefs.steeringWheelPttOnlyEnabled
        binding.cbLabBargeIn.isChecked = prefs.bargeInPriorityListenEnabled
        binding.cbLabDpdfNet.isChecked = prefs.labEnableDpdfNet
        binding.cbLabCarMicDsp.isChecked = prefs.labEnableCarMicDsp
        binding.cbLabTwoChAec.isChecked = prefs.twoChannelMusicAecEnabled
        val mcAdapter = android.widget.ArrayAdapter(this, R.layout.item_spinner_dark, musicCancelModeLabels).apply {
            setDropDownViewResource(R.layout.item_spinner_dropdown_dark)
        }
        binding.spLabMusicCancelMode.adapter = mcAdapter
        binding.spLabMusicCancelMode.setSelection(8)
        binding.cbLabReplyDuringMusic.isChecked = prefs.replyWhileMusicPlayingEnabled

        val ttsDuckPct = prefs.ttsDuckMusicPercent.coerceIn(0, 100)
        binding.cbLabTtsDuck.isChecked = prefs.ttsDuckMusicEnabled
        binding.cbLabTtsDuck.text = "Hạ nhạc khi TTS: $ttsDuckPct%"
        binding.sbLabTtsDuck.progress = ttsDuckPct


        if (prefs.labPreferGoogleMaps) {
            binding.rbNavGoogle.isChecked = true
        } else {
            binding.rbNavVietmap.isChecked = true
        }
        binding.tvLabTtsPreset.text = "Giọng đọc TTS: ${prefs.ttsVoicePreset.name}"
        binding.cbLabBypassGates.isChecked = prefs.labBypassVoiceGates
        val wScale = prefs.widgetScalePercent.coerceIn(60, 480)
        binding.sbLabWidgetScale.progress = wScale - 60
        binding.tvLabWidgetScale.text = "Khung Widget: $wScale%"
        val fSp = prefs.overlayFontSp.coerceIn(11, 72)
        binding.sbLabFontSize.progress = fSp - 11
        binding.tvLabFontSize.text = "Cỡ chữ Widget: $fSp sp"
        } finally {
            isBindingUi = false
        }
    }

    private fun bindListeners() {
        binding.btnLabClose.setOnClickListener { finish() }

        binding.btnLabResetDefault.setOnClickListener {
            prefs.zingPlayMode = 0
            prefs.micPresetMode = 0
            prefs.micAudioSourceOverride = 0
            prefs.micSensitivityPercent = 120
            prefs.labEndOfSpeechMs = 700
            prefs.alwaysOnVoiceEnabled = true
            prefs.bargeInPriorityListenEnabled = true
            prefs.labEnableDpdfNet = false
            prefs.labEnableCarMicDsp = false
            prefs.twoChannelMusicAecEnabled = false
            prefs.replyWhileMusicPlayingEnabled = true
            prefs.ttsDuckMusicEnabled = true
            prefs.ttsDuckMusicPercent = 35
            prefs.labPreferGoogleMaps = false
            prefs.labBypassVoiceGates = false
            // Giữ nguyên kích cỡ khung HUD & cỡ chữ người dùng đã chỉnh
            refreshServicePrefsLive()
            ratings.clear()
            saveRatings()
            logLines.clear()
            prefs.labLogHistory = ""
            bindInitialState()
            appendLog("🔄 Đã đặt lại toàn bộ về chuẩn gốc (Zing v3.53.52 + Mic v3.55.10, tắt lọc nặng).")
            Toast.makeText(this, "Đã reset về chuẩn v3.55.41", Toast.LENGTH_SHORT).show()
        }

        binding.rgZingMode.setOnCheckedChangeListener { _, checkedId ->
            if (isBindingUi) return@setOnCheckedChangeListener
            val mode = when (checkedId) {
                binding.rbZingMode0.id -> 0
                binding.rbZingMode1.id -> 1
                binding.rbZingMode2.id -> 2
                binding.rbZingMode3.id -> 3
                binding.rbZingMode4.id -> 4
                binding.rbZingMode5.id -> 5
                binding.rbZingMode6.id -> 6
                binding.rbZingMode7.id -> 7
                binding.rbZingMode8.id -> 8
                binding.rbZingMode9.id -> 9
                else -> 0
            }
            prefs.zingPlayMode = mode
            if (prefs.useFrozenZingHiddenPlayer) {
                prefs.useFrozenZingHiddenPlayer = false
                appendLog("🎵 Chọn Zing MP3 -> ${zingModeLabels[mode]} (đã tắt khóa Cách 2 trong Cài đặt để Mic dùng ngay cách này)")
                Toast.makeText(this, "Mic sẽ dùng ngay Cách ${mode + 1} (đã tắt khóa Cách 2)", Toast.LENGTH_SHORT).show()
            } else {
                appendLog("🎵 Chọn Zing MP3 -> ${zingModeLabels[mode]}")
            }
        }

        binding.btnLabEnableAccessibility.setOnClickListener {
            runCatching {
                startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }
        refreshAccessibilityWarningBanner()

        binding.btnLabInspectZing.setOnClickListener {
            appendLog("🔍 Đang soi cấu trúc & quyền điều khiển Zing MP3 trên đầu OXPRO...")
            LocalVoiceCommandRouter.inspectZingCapabilitiesFromLab(applicationContext) { msg ->
                mainHandler.post { appendLog("   $msg") }
            }
        }

        binding.btnLabTestZing.setOnClickListener {
            val mode = prefs.zingPlayMode.coerceIn(0, zingModeLabels.lastIndex)
            val query = binding.etLabZingQuery.text?.toString()?.trim().orEmpty()
            appendLog("▶ Đang thử [${zingModeLabels[mode]}] với bài: '${query.ifBlank { "(bất kỳ)" }}'...")
            val appCtx = applicationContext
            LocalVoiceCommandRouter.testZingModeFromLab(this, mode, query) { msg ->
                mainHandler.post {
                    if (!isFinishing && !isDestroyed) {
                        appendLog("   $msg")
                    } else {
                        appendLogPersistedOnly(appCtx, "   $msg")
                    }
                }
            }
        }

        binding.btnLabZingOk.setOnClickListener {
            val label = "Zing[${prefs.zingPlayMode + 1}] ${zingModeLabels.getOrElse(prefs.zingPlayMode) { "" }}"
            ratings[label] = "✅ ĐÚNG"
            saveRatings()
            appendLog("✅ Đã đánh dấu: $label -> CHẠY NGON")
            Toast.makeText(this, "Đã lưu: Zing Cách ${prefs.zingPlayMode + 1} ✅ ĐÚNG", Toast.LENGTH_SHORT).show()
        }

        binding.btnLabZingFail.setOnClickListener {
            val label = "Zing[${prefs.zingPlayMode + 1}] ${zingModeLabels.getOrElse(prefs.zingPlayMode) { "" }}"
            ratings[label] = "❌ LỖI"
            saveRatings()
            appendLog("❌ Đã đánh dấu: $label -> KHÔNG CHẠY")
            Toast.makeText(this, "Đã lưu: Zing Cách ${prefs.zingPlayMode + 1} ❌ LỖI", Toast.LENGTH_SHORT).show()
        }

        binding.rgMicPreset.setOnCheckedChangeListener { _, checkedId ->
            if (isBindingUi) return@setOnCheckedChangeListener
            val preset = when (checkedId) {
                binding.rbMicPreset0.id -> 0
                binding.rbMicPreset1.id -> 1
                binding.rbMicPreset2.id -> 2
                binding.rbMicPreset3.id -> 3
                else -> 0
            }
            prefs.micPresetMode = preset
            appendLog("🎤 Chọn Mic -> ${micPresetLabels[preset]}")
        }

        binding.rgMicSource.setOnCheckedChangeListener { _, checkedId ->
            if (isBindingUi) return@setOnCheckedChangeListener
            val src = when (checkedId) {
                binding.rbMicSrc0.id -> 0
                binding.rbMicSrc1.id -> 1
                binding.rbMicSrc2.id -> 2
                binding.rbMicSrc3.id -> 3
                else -> 0
            }
            prefs.micAudioSourceOverride = src
            appendLog("🔌 Nguồn Mic -> ${micSourceLabels[src]}")
        }

        binding.sbLabMicSens.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val pct = (progress + 50).coerceIn(50, 300)
                binding.tvLabMicSens.text = "Độ nhạy Mic: $pct%"
                if (fromUser) prefs.micSensitivityPercent = pct
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {
                appendLog("🎚️ Độ nhạy Mic -> ${prefs.micSensitivityPercent}%")
            }
        })

        binding.sbLabEndSilence.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val ms = (400 + progress * 10).coerceIn(400, 2000)
                binding.tvLabEndSilence.text = "Chờ dứt câu: ${ms}ms"
                if (fromUser) prefs.labEndOfSpeechMs = ms
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {
                appendLog("⏱️ Chờ dứt câu -> ${prefs.labEndOfSpeechMs}ms")
            }
        })

        binding.cbLabAlwaysOn.setOnCheckedChangeListener { _, checked ->
            if (isBindingUi) return@setOnCheckedChangeListener
            prefs.alwaysOnVoiceEnabled = checked
            if (checked && prefs.steeringWheelPttOnlyEnabled) {
                prefs.steeringWheelPttOnlyEnabled = false
                isBindingUi = true
                binding.cbLabSteeringPttOnly.isChecked = false
                isBindingUi = false
            }
            refreshServicePrefsLive()
            appendLog("🎙️ Nghe rảnh tay -> ${if (checked) "BẬT" else "TẮT"}")
        }

        binding.cbLabSteeringPttOnly.setOnCheckedChangeListener { _, checked ->
            if (isBindingUi) return@setOnCheckedChangeListener
            prefs.steeringWheelPttOnlyEnabled = checked
            if (checked) {
                prefs.alwaysOnVoiceEnabled = false
                isBindingUi = true
                binding.cbLabAlwaysOn.isChecked = false
                isBindingUi = false
            }
            refreshServicePrefsLive()
            appendLog("🎯 Chỉ nghe khi bấm nút vô lăng (Tắt mic 24/7) -> ${if (checked) "BẬT (đã đóng hẳn mic nền)" else "TẮT"}")
        }

        binding.cbLabInterceptKiki.setOnCheckedChangeListener { _, checked ->
            if (isBindingUi) return@setOnCheckedChangeListener
            prefs.interceptKikiOnSteeringEnabled = checked
            appendLog("⚡ Chặn đè Kiki trên vô lăng -> ${if (checked) "BẬT" else "TẮT"}")
        }

        binding.btnLabOpenAssistSettings.setOnClickListener {
            val opened = runCatching {
                startActivity(Intent(android.provider.Settings.ACTION_VOICE_INPUT_SETTINGS))
                true
            }.getOrElse {
                runCatching {
                    startActivity(Intent(android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
                    true
                }.getOrDefault(false)
            }
            appendLog("⚙️ Mở cài đặt Trợ lý mặc định (chọn Fadil HUD thay Kiki) -> $opened")
        }

        binding.btnLabLearnSteeringKey.setOnClickListener {
            if (com.fadil.obdhud.service.OxproAccessibilityService.instance == null) {
                Toast.makeText(this, "Hãy bật quyền Trợ năng trước để học phím vô lăng!", Toast.LENGTH_LONG).show()
                appendLog("⚠️ Chưa bật Trợ năng nên chưa thể học mã phím vô lăng.")
                return@setOnClickListener
            }
            com.fadil.obdhud.service.OxproAccessibilityService.onSteeringKeyLearned = { code, name ->
                mainHandler.post {
                    appendLog("✅ Đã học phím vô lăng: $name (keyCode=$code). Từ giờ bấm phím này là mở mic Fadil-HUD!")
                    Toast.makeText(this, "Đã lưu phím vô lăng: $name", Toast.LENGTH_LONG).show()
                }
            }
            com.fadil.obdhud.service.OxproAccessibilityService.isLearningSteeringKey = true
            appendLog("🎮 Đang chờ 10s... Hãy BẤM 1 LẦN vào nút Giọng nói trên vô lăng ngay bây giờ!")
            Toast.makeText(this, "Hãy bấm 1 lần nút Giọng nói trên vô lăng!", Toast.LENGTH_LONG).show()
            mainHandler.postDelayed({
                if (com.fadil.obdhud.service.OxproAccessibilityService.isLearningSteeringKey) {
                    com.fadil.obdhud.service.OxproAccessibilityService.isLearningSteeringKey = false
                    appendLog("⏱️ Hết 10s chưa nhận mã phím (đầu OXPRO dùng Intent/Kiki trực tiếp -> dùng nút Chặn đè Kiki hoặc Trợ lý mặc định).")
                }
            }, 10_000L)
        }

        binding.cbLabBargeIn.setOnCheckedChangeListener { _, checked ->
            if (isBindingUi) return@setOnCheckedChangeListener
            prefs.bargeInPriorityListenEnabled = checked
            appendLog("🗣️ Ngắt lời (Barge-In) -> ${if (checked) "BẬT" else "TẮT"}")
        }

        binding.cbLabDpdfNet.setOnCheckedChangeListener { _, checked ->
            if (isBindingUi) return@setOnCheckedChangeListener
            prefs.labEnableDpdfNet = checked
            if (checked) refreshServicePrefsLive()
            appendLog("🧠 Lọc AI DPDFNet -> ${if (checked) "BẬT" else "TẮT"}")
        }

        binding.cbLabCarMicDsp.setOnCheckedChangeListener { _, checked ->
            if (isBindingUi) return@setOnCheckedChangeListener
            prefs.labEnableCarMicDsp = checked
            appendLog("🎛️ Tiền xử lý DSP/AGC2 -> ${if (checked) "BẬT" else "TẮT"}")
        }

        binding.cbLabTwoChAec.setOnCheckedChangeListener { _, checked ->
            if (isBindingUi) return@setOnCheckedChangeListener
            if (checked) {
                if (ObdForegroundService.isMusicAecCaptureActive) {
                    prefs.twoChannelMusicAecEnabled = true
                    refreshServicePrefsLive()
                    appendLog("🎧 Khử vọng nhạc 2 kênh (AEC) -> BẬT | ${ObdForegroundService.getMusicAecStatusSummary()}")
                } else {
                    appendLog("🎧 Đang xin quyền AudioPlaybackCapture (MediaProjection) để bật AEC 2 kênh thật...")
                    requestMusicAecMediaProjection(startTestAfterGrant = false)
                }
            } else {
                prefs.twoChannelMusicAecEnabled = false
                runCatching {
                    startService(Intent(this, ObdForegroundService::class.java).setAction(ObdForegroundService.ACTION_STOP_MUSIC_AEC_CAPTURE))
                }
                appendLog("🎧 Khử vọng nhạc 2 kênh (AEC) -> TẮT")
            }
        }

        binding.cbLabReplyDuringMusic.setOnCheckedChangeListener { _, checked ->
            if (isBindingUi) return@setOnCheckedChangeListener
            prefs.replyWhileMusicPlayingEnabled = checked
            appendLog("🎶 Trả lời khi đang phát nhạc -> ${if (checked) "BẬT" else "TẮT"}")
        }

        binding.cbLabTtsDuck.setOnCheckedChangeListener { _, checked ->
            if (isBindingUi) return@setOnCheckedChangeListener
            prefs.ttsDuckMusicEnabled = checked
            appendLog("🔉 Hạ nhạc khi TTS -> ${if (checked) "BẬT (${prefs.ttsDuckMusicPercent}%)" else "TẮT"}")
        }

        binding.sbLabTtsDuck.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                binding.cbLabTtsDuck.text = "Hạ nhạc khi TTS: $progress%"
                if (fromUser) prefs.ttsDuckMusicPercent = progress
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {
                appendLog("🔉 Mức hạ nhạc khi TTS -> ${prefs.ttsDuckMusicPercent}%")
            }
        })

        binding.rgNavApp.setOnCheckedChangeListener { _, checkedId ->
            if (isBindingUi) return@setOnCheckedChangeListener
            val preferGoogle = checkedId == binding.rbNavGoogle.id
            prefs.labPreferGoogleMaps = preferGoogle
            appendLog("🗺️ Bản đồ ưu tiên -> ${if (preferGoogle) "Google Maps" else "Vietmap Live"}")
        }

        binding.btnLabCycleTtsPreset.setOnClickListener {
            val all = TtsVoicePreset.values()
            val curIdx = all.indexOf(prefs.ttsVoicePreset).coerceAtLeast(0)
            val next = all[(curIdx + 1) % all.size]
            prefs.ttsVoicePreset = next
            refreshServicePrefsLive()
            binding.tvLabTtsPreset.text = "Giọng đọc TTS: ${next.name}"
            appendLog("🗣️ Đổi giọng đọc TTS -> ${next.name}")
        }

        binding.btnLabTestMic.setOnClickListener {
            if (isMusicCancelTesting) finishMusicCancelTest(cancelled = true)
            if (isMicTesting) stopLiveMicTest() else startLiveMicTest()
        }

        binding.btnLabTestMusicCancel.setOnClickListener {
            if (isMusicCancelTesting) {
                finishMusicCancelTest(cancelled = true)
            } else {
                if (isMicTesting) stopLiveMicTest()
                startMusicCancelTest()
            }
        }

        binding.btnLabMicOk.setOnClickListener {
            val label = "Mic[${prefs.micPresetMode + 1}/${micSourceLabels.getOrElse(prefs.micAudioSourceOverride) { "" }}/${prefs.micSensitivityPercent}%/DPDF=${prefs.labEnableDpdfNet}/DSP=${prefs.labEnableCarMicDsp}/AEC=${prefs.twoChannelMusicAecEnabled}/${prefs.labEndOfSpeechMs}ms]"
            ratings[label] = "✅ ĐÚNG"
            saveRatings()
            appendLog("✅ Đã đánh dấu: $label -> MIC NGON")
            Toast.makeText(this, "Đã lưu: Mic cấu hình hiện tại ✅ ĐÚNG", Toast.LENGTH_SHORT).show()
        }

        binding.btnLabMicFail.setOnClickListener {
            val label = "Mic[${prefs.micPresetMode + 1}/${micSourceLabels.getOrElse(prefs.micAudioSourceOverride) { "" }}/${prefs.micSensitivityPercent}%/DPDF=${prefs.labEnableDpdfNet}/DSP=${prefs.labEnableCarMicDsp}/AEC=${prefs.twoChannelMusicAecEnabled}/${prefs.labEndOfSpeechMs}ms]"
            ratings[label] = "❌ LỖI"
            saveRatings()
            appendLog("❌ Đã đánh dấu: $label -> MIC LỖI")
            Toast.makeText(this, "Đã lưu: Mic cấu hình hiện tại ❌ LỖI", Toast.LENGTH_SHORT).show()
        }

        binding.btnLabTestYt.setOnClickListener {
            val q = binding.etLabZingQuery.text?.toString()?.trim().orEmpty().ifBlank { "nhạc trẻ remix" }
            val used = LocalVoiceCommandRouter.playMusicLikeKiki(this, q, preferYouTube = true)
            appendLog("▶ Thử YouTube ('$q') -> Kết quả: ${used ?: "Không tìm thấy YouTube"}")
        }

        binding.btnLabTestNav.setOnClickListener {
            val res = LocalVoiceCommandRouter.tryHandleLocalCommand(this, "dẫn đường đi Hà Nội", null)
            appendLog("🗺️ Thử Dẫn đường -> ${res.spokenReply.ifBlank { "Không mở được app bản đồ" }}")
        }

        binding.btnLabTestTts.setOnClickListener {
            startService(
                Intent(this, ObdForegroundService::class.java)
                    .setAction(ObdForegroundService.ACTION_SPEAK_TEXT)
                    .putExtra(ObdForegroundService.EXTRA_SPEAK_TEXT, "Kiểm tra loa trợ lý Fadil trên đầu ô tô, nếu anh nghe rõ là loa hoạt động tốt ạ.")
                    .putExtra(ObdForegroundService.EXTRA_SPEAK_QUEUE, false)
            )
            appendLog("🔊 Đã gửi lệnh đọc thử TTS (${prefs.ttsVoicePreset.name}) ra loa xe.")
        }

        binding.btnLabCheckPerms.setOnClickListener {
            val micOk = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            val overlayOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) Settings.canDrawOverlays(this) else true
            val accOk = OxproAccessibilityService.instance != null
            val notifOk = OxproNotificationListenerService.instance != null
            val report = "🛡️ Quyền: Mic=${if (micOk) "✅" else "❌"} | Overlay=${if (overlayOk) "✅" else "❌"} | Trợ năng=${if (accOk) "✅" else "❌"} | Thông báo=${if (notifOk) "✅" else "❌"}"
            appendLog(report)
            Toast.makeText(this, report, Toast.LENGTH_LONG).show()
        }

        binding.cbLabBypassGates.setOnCheckedChangeListener { _, checked ->
            if (isBindingUi) return@setOnCheckedChangeListener
            prefs.labBypassVoiceGates = checked
            appendLog("⚡ Bỏ qua cổng chặn giọng nói -> ${if (checked) "BẬT (nghe là xử lý ngay)" else "TẮT (chuẩn)"}")
        }

        fun applyWidgetScale(pct: Int) {
            val clamped = pct.coerceIn(60, 480)
            prefs.widgetScalePercent = clamped
            binding.sbLabWidgetScale.progress = clamped - 60
            binding.tvLabWidgetScale.text = "Khung Widget: $clamped%"
            refreshOverlayLive()
            appendLog("📐 Khung Widget nổi -> $clamped%")
        }

        binding.sbLabWidgetScale.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val pct = (progress + 60).coerceIn(60, 480)
                binding.tvLabWidgetScale.text = "Khung Widget: $pct%"
                if (fromUser) {
                    prefs.widgetScalePercent = pct
                    refreshOverlayLive()
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {
                appendLog("📐 Khung Widget nổi -> ${prefs.widgetScalePercent}%")
            }
        })
        binding.btnWidgetSmall.setOnClickListener { applyWidgetScale(75) }
        binding.btnWidgetMed.setOnClickListener { applyWidgetScale(100) }
        binding.btnWidgetLarge.setOnClickListener { applyWidgetScale(125) }
        binding.btnWidgetXL.setOnClickListener { applyWidgetScale(150) }

        fun applyFontSize(sp: Int) {
            val clamped = sp.coerceIn(11, 72)
            prefs.overlayFontSp = clamped
            binding.sbLabFontSize.progress = clamped - 11
            binding.tvLabFontSize.text = "Cỡ chữ Widget: $clamped sp"
            refreshOverlayLive()
            appendLog("🔤 Cỡ chữ Widget nổi -> $clamped sp")
        }

        binding.sbLabFontSize.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val sp = (progress + 11).coerceIn(11, 72)
                binding.tvLabFontSize.text = "Cỡ chữ Widget: $sp sp"
                if (fromUser) {
                    prefs.overlayFontSp = sp
                    refreshOverlayLive()
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {
                appendLog("🔤 Cỡ chữ Widget nổi -> ${prefs.overlayFontSp} sp")
            }
        })
        binding.btnFontSmall.setOnClickListener { applyFontSize(12) }
        binding.btnFontMed.setOnClickListener { applyFontSize(14) }
        binding.btnFontLarge.setOnClickListener { applyFontSize(17) }
        binding.btnFontXL.setOnClickListener { applyFontSize(20) }

        binding.btnLabShowDrops.setOnClickListener {
            val drops = VoiceConversationCoordinator.getRecentDrops()
            if (drops.isEmpty()) {
                appendLog("🔍 Chưa ghi nhận câu nói nào bị chặn từ lúc mở app.")
            } else {
                appendLog("🔍 ${drops.size} câu bị chặn gần nhất:")
                drops.takeLast(8).forEach { appendLog("   $it") }
            }
        }

        binding.btnLabSendGemini.setOnClickListener {
            sendLabReportToGemini()
        }
    }


    private fun refreshOverlayLive() {
        mainHandler.removeCallbacks(overlayRefreshRunnable)
        mainHandler.postDelayed(overlayRefreshRunnable, 80L)
    }

    private fun refreshServicePrefsLive() {
        runCatching {
            startService(Intent(this, ObdForegroundService::class.java).setAction(ObdForegroundService.ACTION_REFRESH_PREFS))
        }
    }

    private fun startLiveMicTest() {
        isMicTesting = true
        AlwaysOnVoiceWatcher.isMicTestModeActive = true
        binding.btnLabTestMic.text = "⏹ Dừng Test Mic"
        binding.tvLabMicLive.text = "🎤 Đang nghe trực tiếp... Anh nói thử 1 câu bất kỳ!"
        appendLog("🎤 Bắt đầu Test Mic (Mức ${prefs.micPresetMode + 1}, Nguồn ${micSourceLabels.getOrElse(prefs.micAudioSourceOverride) { "" }}, Nhạy ${prefs.micSensitivityPercent}%, Dứt câu ${prefs.labEndOfSpeechMs}ms, DPDF=${prefs.labEnableDpdfNet}, DSP=${prefs.labEnableCarMicDsp}, AEC=${prefs.twoChannelMusicAecEnabled}).")

        AlwaysOnVoiceWatcher.liveTestLevelListener = { _, rms, inSpeech ->
            mainHandler.post {
                if (isMicTesting) {
                    val tag = if (inSpeech) "🟢 ĐANG BẮT GIỌNG" else "⚪ Đang chờ"
                    binding.tvLabMicLive.text = "$tag | RMS=${rms.toInt()} | Nhạy=${prefs.micSensitivityPercent}% | Dứt=${prefs.labEndOfSpeechMs}ms"
                }
            }
        }
        AlwaysOnVoiceWatcher.liveTestTranscriptListener = { text, engineTag ->
            mainHandler.post {
                if (isMicTesting) {
                    binding.tvLabMicLive.text = "🗣️ Nghe được ($engineTag): “$text”"
                    appendLog("   🗣️ [$engineTag] nghe được: “$text”")
                }
            }
        }
    }

    private fun stopLiveMicTest() {
        if (!isMicTesting) return
        isMicTesting = false
        AlwaysOnVoiceWatcher.isMicTestModeActive = false
        AlwaysOnVoiceWatcher.liveTestLevelListener = null
        AlwaysOnVoiceWatcher.liveTestTranscriptListener = null
        binding.btnLabTestMic.text = "🎤 Bật Test Mic trực tiếp"
        appendLog("⏹ Đã dừng Test Mic trực tiếp.")
    }

    private fun applyMusicCancelPresetToUiAndPrefs(p: MusicCancelPreset) {
        prefs.labEnableDpdfNet = p.dpdf
        prefs.labEnableCarMicDsp = p.dsp
        prefs.twoChannelMusicAecEnabled = p.aec2ch
        prefs.micAudioSourceOverride = p.audioSource
        prefs.micSensitivityPercent = p.sensitivityPct.coerceIn(50, 300)
        prefs.micPresetMode = p.micPreset.coerceIn(0, 3)
        isBindingUi = true
        try {
            binding.cbLabDpdfNet.isChecked = p.dpdf
            binding.cbLabCarMicDsp.isChecked = p.dsp
            binding.cbLabTwoChAec.isChecked = p.aec2ch
            when (prefs.micAudioSourceOverride) {
                0 -> binding.rbMicSrc0.isChecked = true
                1 -> binding.rbMicSrc1.isChecked = true
                2 -> binding.rbMicSrc2.isChecked = true
                3 -> binding.rbMicSrc3.isChecked = true
            }
            when (prefs.micPresetMode) {
                0 -> binding.rbMicPreset0.isChecked = true
                1 -> binding.rbMicPreset1.isChecked = true
                2 -> binding.rbMicPreset2.isChecked = true
                3 -> binding.rbMicPreset3.isChecked = true
            }
            binding.sbLabMicSens.progress = (prefs.micSensitivityPercent - 50).coerceIn(0, 250)
            binding.tvLabMicSens.text = "Độ nhạy Mic: ${prefs.micSensitivityPercent}%"
        } finally {
            isBindingUi = false
        }
        refreshServicePrefsLive()
    }

    private fun startMusicCancelTest() {
        val sel = binding.spLabMusicCancelMode.selectedItemPosition
        musicCancelSavedDpdf = prefs.labEnableDpdfNet
        musicCancelSavedDsp = prefs.labEnableCarMicDsp
        musicCancelSavedAec = prefs.twoChannelMusicAecEnabled
        musicCancelSavedAudioSrc = prefs.micAudioSourceOverride
        musicCancelSavedSens = prefs.micSensitivityPercent
        musicCancelSavedMicPreset = prefs.micPresetMode
        musicCancelQueue.clear()
        musicCancelResults.clear()
        val needsProjection = (sel == 8 || sel == 9 || sel == 10 || sel == 11)
        if (needsProjection && !ObdForegroundService.isMusicAecCaptureActive) {
            appendLog("📡 Chế độ Hướng 1 cần cấp quyền AudioPlaybackCapture (MediaProjection) 1 lần -> đang mở hộp thoại...")
            requestMusicAecMediaProjection(startTestAfterGrant = true)
            return
        }
        musicCancelIsAutoSuite = (sel == 10 || sel == 11)
        when (sel) {
            10 -> listOf(8, 9).forEach { idx -> musicCancelQueue.addLast(musicCancelPresets[idx]) }
            11 -> musicCancelPresets.forEach { musicCancelQueue.addLast(it) }
            else -> musicCancelQueue.addLast(musicCancelPresets.getOrElse(sel) { musicCancelPresets.first() })
        }

        val am = getSystemService(android.content.Context.AUDIO_SERVICE) as? android.media.AudioManager
        musicCancelWasMusicPlaying = runCatching { am?.isMusicActive == true }.getOrDefault(false)
        isMusicCancelTesting = true
        AlwaysOnVoiceWatcher.isMicTestModeActive = true
        binding.btnLabTestMusicCancel.text = "⏹ Dừng đo"
        val playTag = if (musicCancelWasMusicPlaying) "Nhạc ĐANG PHÁT" else "⚠️ Chưa thấy nhạc phát"
        val suiteLabel = when (sel) {
            10 -> "So sánh nhanh 2 mức Hướng 1 (CĐ9 + CĐ10)"
            11 -> "So sánh toàn bộ 10 chế độ"
            else -> musicCancelQueue.first().shortName
        }
        appendLog("🎧 Bắt đầu Test khử nhạc nền ($suiteLabel) | $playTag")
        if (ObdForegroundService.isMusicAecCaptureActive) {
            appendLog("📡 Telemetry AEC 2 kênh: ${ObdForegroundService.getMusicAecStatusSummary()}")
        }
        runNextMusicCancelStep()
    }

    private fun runNextMusicCancelStep() {
        if (!isMusicCancelTesting) return
        val next = musicCancelQueue.removeFirstOrNull()
        if (next == null) {
            finishMusicCancelTest(cancelled = false)
            return
        }
        musicCancelActivePreset = next
        applyMusicCancelPresetToUiAndPrefs(next)
        AlwaysOnVoiceWatcher.liveTestLevelListener = null
        AlwaysOnVoiceWatcher.liveTestTranscriptListener = null

        val stepIdx = musicCancelResults.size + 1
        val totalSteps = musicCancelResults.size + 1 + musicCancelQueue.size
        binding.tvLabMusicCancelStatus.text = "⏳ [$stepIdx/$totalSteps] Nạp ${next.shortName} (chờ 1.5s ổn định)..."

        val settleRunnable = Runnable {
            if (!isMusicCancelTesting) return@Runnable
            musicCancelInSpeakPhase = false
            musicCancelFrames = 0
            musicCancelSpeechFrames = 0
            musicCancelSpeakFrames = 0
            musicCancelSpeakDetectFrames = 0
            musicCancelRmsSum = 0.0
            musicCancelRmsPeak = 0.0
            musicCancelSilentLeaks.clear()
            musicCancelSpeakHeard.clear()
            musicCancelDrops = 0
            val am = getSystemService(android.content.Context.AUDIO_SERVICE) as? android.media.AudioManager

            AlwaysOnVoiceWatcher.liveTestLevelListener = { _, rms, inSpeech ->
                mainHandler.post {
                    if (!isMusicCancelTesting) return@post
                    val r = rms.toDouble()
                    if (runCatching { am?.isMusicActive == true }.getOrDefault(false)) musicCancelWasMusicPlaying = true
                    if (!musicCancelInSpeakPhase) {
                        musicCancelFrames++
                        musicCancelRmsSum += r
                        if (r > musicCancelRmsPeak) musicCancelRmsPeak = r
                        if (inSpeech) musicCancelSpeechFrames++
                        val pct = if (musicCancelFrames > 0) (musicCancelSpeechFrames * 100) / musicCancelFrames else 0
                        binding.tvLabMusicCancelStatus.text = "🤫 [$stepIdx/$totalSteps] PHA 1 (5s IM LẶNG) ${next.shortName} | RMS=${r.toInt()} | Nhầm=$pct% | Lọt=${musicCancelSilentLeaks.size}"
                    } else {
                        musicCancelSpeakFrames++
                        if (inSpeech) musicCancelSpeakDetectFrames++
                        val spPct = if (musicCancelSpeakFrames > 0) (musicCancelSpeakDetectFrames * 100) / musicCancelSpeakFrames else 0
                        binding.tvLabMusicCancelStatus.text = "🗣️ [$stepIdx/$totalSteps] PHA 2 (6s NÓI NGAY!) ${next.shortName} | Bắt giọng=$spPct% | Nghe=${musicCancelSpeakHeard.size} câu"
                    }
                }
            }
            AlwaysOnVoiceWatcher.liveTestTranscriptListener = { text, engineTag ->
                mainHandler.post {
                    if (!isMusicCancelTesting) return@post
                    val clean = text.trim()
                    val isUnclearHint = clean.startsWith("(Có tiếng nhưng chưa rõ")
                    if (clean.isNotEmpty() && !isUnclearHint) {
                        if (!musicCancelInSpeakPhase) {
                            musicCancelSilentLeaks.add("[$engineTag] $clean")
                            appendLog("   ⚠️ [${next.shortName} - Pha 1 Im lặng] Lọt nhạc [$engineTag]: “$clean”")
                        } else {
                            musicCancelSpeakHeard.add(clean)
                            appendLog("   🗣️ [${next.shortName} - Pha 2 Nói] Nghe được [$engineTag]: “$clean”")
                        }
                    }
                }
            }

            // Sau 5 giây im lặng -> kêu tiếng BÍP nhẹ (STREAM_MUSIC) chuyển sang Pha 2 (6 giây nói thử)
            val startSpeakPhase = Runnable {
                if (!isMusicCancelTesting) return@Runnable
                musicCancelInSpeakPhase = true
                runCatching {
                    val tg = android.media.ToneGenerator(android.media.AudioManager.STREAM_MUSIC, 75)
                    tg.startTone(android.media.ToneGenerator.TONE_PROP_BEEP, 160)
                    mainHandler.postDelayed({ runCatching { tg.release() } }, 300L)
                }
                binding.tvLabMusicCancelStatus.text = "🗣️ [$stepIdx/$totalSteps] BÍP! NÓI THỬ NGAY (6s): 'Nhiệt độ nước' hoặc 'Mở nhạc'!"
                appendLog("   🔔 [${next.shortName}] Chuyển Pha 2 (6s): hãy nói thử 1 câu xuyên qua nhạc...")

                val measureDone = Runnable {
                    if (!isMusicCancelTesting) return@Runnable
                    val avgRms = if (musicCancelFrames > 0) (musicCancelRmsSum / musicCancelFrames).toInt() else 0
                    val peakRms = musicCancelRmsPeak.toInt()
                    val silentFalsePct = if (musicCancelFrames > 0) (musicCancelSpeechFrames * 100) / musicCancelFrames else 0
                    val speakDetectPct = if (musicCancelSpeakFrames > 0) (musicCancelSpeakDetectFrames * 100) / musicCancelSpeakFrames else 0
                    val res = MusicCancelResult(
                        preset = next,
                        avgRms = avgRms,
                        peakRms = peakRms,
                        silentFalseWakePct = silentFalsePct,
                        silentLeakedCount = musicCancelSilentLeaks.size,
                        speakDetectPct = speakDetectPct,
                        speakHeardTexts = musicCancelSpeakHeard.toList(),
                        dropsCount = musicCancelDrops,
                        frames = musicCancelFrames
                    )
                    musicCancelResults.add(res)
                    val verdict = when {
                        res.frames == 0 -> "⚠️ KHÔNG TÍN HIỆU"
                        !res.heardUser -> "❌ ĐIẾC MIC (chặn luôn giọng nói)"
                        res.silentFalseWakePct < 20 && res.silentLeakedCount == 0 -> "✅ ĐẠT CHUẨN (Chặn nhạc + Nghe rõ)"
                        res.silentFalseWakePct <= 45 -> "⚠️ KHÁ (Nghe được, còn lọt nhẹ)"
                        else -> "❌ LỌT NHẠC NHIỀU"
                    }
                    val heardPreview = res.speakHeardTexts.joinToString(" / ").ifBlank { "(không nghe được)" }
                    appendLog("   📊 [${next.shortName}] $verdict | Im lặng: nhầm=${res.silentFalseWakePct}%, lọt=${res.silentLeakedCount} | Lúc nói: bắt=${res.speakDetectPct}%, nghe='$heardPreview'")
                    runNextMusicCancelStep()
                }
                musicCancelStepRunnable = measureDone
                mainHandler.postDelayed(measureDone, 6_000L)
            }
            musicCancelStepRunnable = startSpeakPhase
            mainHandler.postDelayed(startSpeakPhase, 5_000L)
        }
        musicCancelStepRunnable = settleRunnable
        mainHandler.postDelayed(settleRunnable, 1_500L)
    }

    private fun finishMusicCancelTest(cancelled: Boolean) {
        if (!isMusicCancelTesting) return
        musicCancelStepRunnable?.let { mainHandler.removeCallbacks(it) }
        musicCancelStepRunnable = null
        isMusicCancelTesting = false
        musicCancelQueue.clear()
        musicCancelActivePreset = null
        AlwaysOnVoiceWatcher.isMicTestModeActive = false
        AlwaysOnVoiceWatcher.liveTestLevelListener = null
        AlwaysOnVoiceWatcher.liveTestTranscriptListener = null
        binding.btnLabTestMusicCancel.text = "▶ Chạy Test khử nhạc"

        if (cancelled) {
            applyMusicCancelPresetToUiAndPrefs(
                MusicCancelPreset(-1, "Khôi phục", musicCancelSavedDpdf, musicCancelSavedDsp, musicCancelSavedAec, musicCancelSavedAudioSrc, musicCancelSavedSens, musicCancelSavedMicPreset)
            )
            binding.tvLabMusicCancelStatus.text = "⏹ Đã dừng đo & khôi phục cấu hình lọc trước đó."
            appendLog("⏹ Đã dừng Test khử nhạc nền.")
            return
        }

        if (musicCancelResults.isEmpty()) {
            binding.tvLabMusicCancelStatus.text = "⚠️ Không có dữ liệu đo."
            return
        }

        val ranked = musicCancelResults.sortedWith(
            compareBy<MusicCancelResult>(
                { if (it.frames == 0) 2 else if (!it.heardUser) 1 else 0 },
                { it.silentLeakedCount },
                { it.silentFalseWakePct },
                { -it.speakDetectPct }
            )
        )
        val best = ranked.first()
        if (musicCancelIsAutoSuite) {
            if (best.heardUser) {
                applyMusicCancelPresetToUiAndPrefs(best.preset)
                val summary = "🏆 TỐT NHẤT: ${best.preset.shortName} (Im lặng: nhầm=${best.silentFalseWakePct}%, lọt=${best.silentLeakedCount} | Nghe rõ: '${best.speakHeardTexts.first()}') — Đã tự áp dụng!"
                binding.tvLabMusicCancelStatus.text = summary
                appendLog("🎧 $summary")
            } else {
                applyMusicCancelPresetToUiAndPrefs(
                    MusicCancelPreset(-1, "Khôi phục", musicCancelSavedDpdf, musicCancelSavedDsp, musicCancelSavedAec, musicCancelSavedAudioSrc, musicCancelSavedSens, musicCancelSavedMicPreset)
                )
                val summary = "⚠️ Cả 4 chế độ đều CHƯA nghe được giọng bạn khi có nhạc — thử tăng Độ nhạy Mic (lên 160–220%) rồi đo lại!"
                binding.tvLabMusicCancelStatus.text = summary
                appendLog("🎧 $summary")
            }
        } else {
            val verdict = when {
                best.frames == 0 -> "⚠️ KHÔNG TÍN HIỆU MIC"
                !best.heardUser -> "❌ ĐIẾC MIC (chặn nhạc nhưng chặn luôn giọng bạn — hãy tăng Độ nhạy Mic!)"
                best.silentFalseWakePct < 20 && best.silentLeakedCount == 0 -> "✅ ĐẠT CHUẨN (Chặn nhạc + Nghe rõ)"
                best.silentFalseWakePct <= 45 -> "⚠️ KHÁ (Nghe được, còn lọt nhẹ)"
                else -> "❌ LỌT NHẠC NHIỀU"
            }
            val heardStr = best.speakHeardTexts.joinToString(" / ").ifBlank { "(không nghe được)" }
            val summary = "${best.preset.shortName}: $verdict | Im lặng: nhầm=${best.silentFalseWakePct}%, lọt=${best.silentLeakedCount} | Nghe='$heardStr'"
            binding.tvLabMusicCancelStatus.text = summary
            appendLog("🎧 KẾT QUẢ: $summary")
        }
    }

    private fun buildGeminiReportText(): String {
        val sb = StringBuilder()
        sb.appendLine("BÁO CÁO KẾT QUẢ LAB TEST TRÊN ĐẦU OXPRO (Fadil-HUD-DNT v${BuildConfig.VERSION_NAME}):")
        sb.appendLine("- Zing MP3: ${zingModeLabels.getOrElse(prefs.zingPlayMode) { "Cách ${prefs.zingPlayMode + 1}" }}")
        sb.appendLine("- Mic: ${micPresetLabels.getOrElse(prefs.micPresetMode) { "Mức ${prefs.micPresetMode + 1}" }} | Nguồn=${micSourceLabels.getOrElse(prefs.micAudioSourceOverride) { "Tự động" }} | Độ nhạy=${prefs.micSensitivityPercent}% | Chờ dứt câu=${prefs.labEndOfSpeechMs}ms")
        sb.appendLine("- Lọc nâng cao: DPDFNet=${prefs.labEnableDpdfNet} | DSP/AGC2=${prefs.labEnableCarMicDsp} | AEC2Ch=${prefs.twoChannelMusicAecEnabled} | Rảnh tay=${prefs.alwaysOnVoiceEnabled} | BargeIn=${prefs.bargeInPriorityListenEnabled} | Trả lời khi có nhạc=${prefs.replyWhileMusicPlayingEnabled}")
        sb.appendLine("- Bỏ qua cổng chặn=${prefs.labBypassVoiceGates} | Khung Widget=${prefs.widgetScalePercent}% | Cỡ chữ=${prefs.overlayFontSp}sp")
        val drops = VoiceConversationCoordinator.getRecentDrops().takeLast(6)
        if (drops.isNotEmpty()) {
            sb.appendLine("- Câu bị chặn gần nhất:")
            drops.forEach { sb.appendLine("  $it") }
        }
        sb.appendLine("- Hạ nhạc & Dẫn đường & TTS: TtsDuck=${prefs.ttsDuckMusicEnabled}(${prefs.ttsDuckMusicPercent}%) | Bản đồ=${if (prefs.labPreferGoogleMaps) "Google Maps" else "Vietmap Live"} | Giọng=${prefs.ttsVoicePreset.name}")
        if (ratings.isNotEmpty()) {
            sb.appendLine("- Đánh dấu thực tế của chủ xe:")
            ratings.forEach { (k, v) -> sb.appendLine("  + $k => $v") }
        }
        val recentLogs = logLines.takeLast(35)
        if (recentLogs.isNotEmpty()) {
            sb.appendLine("- Log test gần nhất:")
            recentLogs.forEach { sb.appendLine("  $it") }
        }
        sb.appendLine("Hãy khóa cứng các chế độ tôi đánh dấu ✅ ĐÚNG và sửa các mục ❌ LỖI.")
        return sb.toString()
    }

    private fun sendLabReportToGemini() {
        val report = buildGeminiReportText()
        runCatching {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("Fadil Lab Report", report))
        }
        appendLog("📤 Đã copy báo cáo & mở luồng Gemini để gửi...")
        val intent = Intent(this, GeminiWebViewActivity::class.java).apply {
            putExtra(GeminiWebViewActivity.EXTRA_BUG_REPORT_URL, RuntimeHealthMonitor.GEMINI_BUG_REPORT_URL)
            putExtra(GeminiWebViewActivity.EXTRA_BUG_REPORT_PROMPT, report)
            putExtra(GeminiWebViewActivity.EXTRA_BUG_REPORT_AUTO_RETURN, false)
        }
        startActivity(intent)
    }

    private fun appendLogPersistedOnly(appCtx: Context, msg: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val p = PrefsManager(appCtx)
        val cur = p.labLogHistory.trim().lines().filter { it.isNotBlank() }.toMutableList()
        cur.add("[$time] $msg")
        while (cur.size > 80) cur.removeAt(0)
        p.labLogHistory = cur.joinToString("\n")
    }

    private fun appendLog(msg: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        logLines.add("[$time] $msg")
        while (logLines.size > 80) logLines.removeAt(0)
        val joined = logLines.joinToString("\n")
        prefs.labLogHistory = joined
        if (!isFinishing && !isDestroyed) {
            binding.tvLabLog.text = joined
            binding.svLabLog.post { binding.svLabLog.fullScroll(android.view.View.FOCUS_DOWN) }
        }
    }
}
