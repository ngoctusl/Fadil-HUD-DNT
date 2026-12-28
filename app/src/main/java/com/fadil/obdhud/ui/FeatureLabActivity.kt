package com.fadil.obdhud.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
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
    private var isMicTesting = false
    private var isBindingUi = false
    private val overlayRefreshRunnable = Runnable {
        runCatching {
            startService(Intent(this, ObdForegroundService::class.java).setAction(ObdForegroundService.ACTION_REFRESH_OVERLAY))
        }
    }

    private val zingModeLabels = listOf(
        "Cách 1 (v3.53.52): MediaBrowserService chạy nền thuần",
        "Cách 2 (v3.55.08): MediaBrowser + duyệt cây & nhắc nhịp",
        "Cách 3 (v3.53.75): MediaSession + phím Play chạy ẩn",
        "Cách 4 (v3.53.72): Đánh thức nhanh Zing rồi tự thu nền",
        "Cách 5 (v3.51.0): Mở thẳng giao diện Zing + bấm Play"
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
            mainHandler.post { appendLog("🚫 BỊ CHẶN ($reason): “$spoken”") }
        }
        appendLog("Mở Lab Test (v${BuildConfig.VERSION_NAME}). Zing=${zingModeLabels.getOrElse(prefs.zingPlayMode) { "?" }} | Mic=${micPresetLabels.getOrElse(prefs.micPresetMode) { "?" }}")
    }

    override fun onResume() {
        super.onResume()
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

        binding.cbLabAlwaysOn.isChecked = prefs.alwaysOnVoiceEnabled
        binding.cbLabBargeIn.isChecked = prefs.bargeInPriorityListenEnabled
        binding.cbLabDpdfNet.isChecked = prefs.labEnableDpdfNet
        binding.cbLabCarMicDsp.isChecked = prefs.labEnableCarMicDsp
        binding.cbLabTwoChAec.isChecked = prefs.twoChannelMusicAecEnabled
        binding.cbLabReplyDuringMusic.isChecked = prefs.replyWhileMusicPlayingEnabled

        val ttsDuckPct = prefs.ttsDuckMusicPercent.coerceIn(0, 100)
        binding.cbLabTtsDuck.isChecked = prefs.ttsDuckMusicEnabled
        binding.cbLabTtsDuck.text = "Hạ nhạc khi TTS: $ttsDuckPct%"
        binding.sbLabTtsDuck.progress = ttsDuckPct

        val voiceDuckPct = prefs.voiceDuckMusicPercent.coerceIn(0, 100)
        binding.cbLabVoiceDuck.isChecked = prefs.voiceDuckMusicEnabled
        binding.cbLabVoiceDuck.text = "Hạ nhạc khi Mic: $voiceDuckPct%"
        binding.sbLabVoiceDuck.progress = voiceDuckPct

        if (prefs.labPreferGoogleMaps) {
            binding.rbNavGoogle.isChecked = true
        } else {
            binding.rbNavVietmap.isChecked = true
        }
        binding.tvLabTtsPreset.text = "Giọng đọc TTS: ${prefs.ttsVoicePreset.name}"
        binding.cbLabBypassGates.isChecked = prefs.labBypassVoiceGates
        val wScale = prefs.widgetScalePercent.coerceIn(60, 160)
        binding.sbLabWidgetScale.progress = wScale - 60
        binding.tvLabWidgetScale.text = "Kích cỡ Widget: $wScale%"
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
            prefs.voiceDuckMusicEnabled = true
            prefs.voiceDuckMusicPercent = 35
            prefs.labPreferGoogleMaps = false
            prefs.labBypassVoiceGates = false
            prefs.widgetScalePercent = 100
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
                else -> 0
            }
            prefs.zingPlayMode = mode
            appendLog("🎵 Chọn Zing MP3 -> ${zingModeLabels[mode]}")
        }

        binding.btnLabTestZing.setOnClickListener {
            val mode = prefs.zingPlayMode
            val query = binding.etLabZingQuery.text?.toString()?.trim().orEmpty()
            appendLog("▶ Đang thử [${zingModeLabels[mode]}] với bài: '${query.ifBlank { "(bất kỳ)" }}'...")
            val appCtx = applicationContext
            LocalVoiceCommandRouter.testZingModeFromLab(appCtx, mode, query) { msg ->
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
            refreshServicePrefsLive()
            appendLog("🎙️ Nghe rảnh tay -> ${if (checked) "BẬT" else "TẮT"}")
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
            prefs.twoChannelMusicAecEnabled = checked
            appendLog("🎧 Khử vọng nhạc 2 kênh (AEC) -> ${if (checked) "BẬT" else "TẮT"}")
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

        binding.cbLabVoiceDuck.setOnCheckedChangeListener { _, checked ->
            if (isBindingUi) return@setOnCheckedChangeListener
            prefs.voiceDuckMusicEnabled = checked
            appendLog("🔉 Hạ nhạc khi Mic nghe -> ${if (checked) "BẬT (${prefs.voiceDuckMusicPercent}%)" else "TẮT"}")
        }

        binding.sbLabVoiceDuck.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                binding.cbLabVoiceDuck.text = "Hạ nhạc khi Mic: $progress%"
                if (fromUser) prefs.voiceDuckMusicPercent = progress
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {
                appendLog("🔉 Mức hạ nhạc khi Mic -> ${prefs.voiceDuckMusicPercent}%")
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
            if (isMicTesting) stopLiveMicTest() else startLiveMicTest()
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
            val clamped = pct.coerceIn(60, 160)
            prefs.widgetScalePercent = clamped
            binding.sbLabWidgetScale.progress = clamped - 60
            binding.tvLabWidgetScale.text = "Kích cỡ Widget: $clamped%"
            refreshOverlayLive()
            appendLog("📐 Kích cỡ Widget nổi -> $clamped%")
        }

        binding.sbLabWidgetScale.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val pct = (progress + 60).coerceIn(60, 160)
                binding.tvLabWidgetScale.text = "Kích cỡ Widget: $pct%"
                if (fromUser) {
                    prefs.widgetScalePercent = pct
                    refreshOverlayLive()
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {
                appendLog("📐 Kích cỡ Widget nổi -> ${prefs.widgetScalePercent}%")
            }
        })
        binding.btnWidgetSmall.setOnClickListener { applyWidgetScale(75) }
        binding.btnWidgetMed.setOnClickListener { applyWidgetScale(100) }
        binding.btnWidgetLarge.setOnClickListener { applyWidgetScale(125) }
        binding.btnWidgetXL.setOnClickListener { applyWidgetScale(150) }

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

    private fun buildGeminiReportText(): String {
        val sb = StringBuilder()
        sb.appendLine("BÁO CÁO KẾT QUẢ LAB TEST TRÊN ĐẦU OXPRO (Fadil-HUD-DNT v${BuildConfig.VERSION_NAME}):")
        sb.appendLine("- Zing MP3: ${zingModeLabels.getOrElse(prefs.zingPlayMode) { "Cách ${prefs.zingPlayMode + 1}" }}")
        sb.appendLine("- Mic: ${micPresetLabels.getOrElse(prefs.micPresetMode) { "Mức ${prefs.micPresetMode + 1}" }} | Nguồn=${micSourceLabels.getOrElse(prefs.micAudioSourceOverride) { "Tự động" }} | Độ nhạy=${prefs.micSensitivityPercent}% | Chờ dứt câu=${prefs.labEndOfSpeechMs}ms")
        sb.appendLine("- Lọc nâng cao: DPDFNet=${prefs.labEnableDpdfNet} | DSP/AGC2=${prefs.labEnableCarMicDsp} | AEC2Ch=${prefs.twoChannelMusicAecEnabled} | Rảnh tay=${prefs.alwaysOnVoiceEnabled} | BargeIn=${prefs.bargeInPriorityListenEnabled} | Trả lời khi có nhạc=${prefs.replyWhileMusicPlayingEnabled}")
        sb.appendLine("- Bỏ qua cổng chặn=${prefs.labBypassVoiceGates} | Kích cỡ Widget=${prefs.widgetScalePercent}%")
        val drops = VoiceConversationCoordinator.getRecentDrops().takeLast(6)
        if (drops.isNotEmpty()) {
            sb.appendLine("- Câu bị chặn gần nhất:")
            drops.forEach { sb.appendLine("  $it") }
        }
        sb.appendLine("- Hạ nhạc & Dẫn đường & TTS: TtsDuck=${prefs.ttsDuckMusicEnabled}(${prefs.ttsDuckMusicPercent}%) | VoiceDuck=${prefs.voiceDuckMusicEnabled}(${prefs.voiceDuckMusicPercent}%) | Bản đồ=${if (prefs.labPreferGoogleMaps) "Google Maps" else "Vietmap Live"} | Giọng=${prefs.ttsVoicePreset.name}")
        if (ratings.isNotEmpty()) {
            sb.appendLine("- Đánh dấu thực tế của chủ xe:")
            ratings.forEach { (k, v) -> sb.appendLine("  + $k => $v") }
        }
        val recentLogs = logLines.takeLast(14)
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
