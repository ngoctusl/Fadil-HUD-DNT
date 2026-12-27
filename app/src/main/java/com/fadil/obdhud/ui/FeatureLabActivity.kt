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
import com.fadil.obdhud.data.PrefsManager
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
 * Cho phép chọn trực tiếp từng cơ chế (Zing MP3, Mic, Nguồn âm thanh, YouTube, Dẫn đường, TTS),
 * chạy thử ngay trên xe, đánh dấu ✅ Đúng / ❌ Lỗi và gửi 1 chạm toàn bộ kết quả về luồng Gemini.
 */
class FeatureLabActivity : AppCompatActivity() {

    private lateinit var binding: ActivityFeatureLabBinding
    private lateinit var prefs: PrefsManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val logLines = mutableListOf<String>()
    private val ratings = linkedMapOf<String, String>()
    private var isMicTesting = false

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
        bindInitialState()
        bindListeners()
        appendLog("Mở Lab Test (v${BuildConfig.VERSION_NAME}). Zing=${zingModeLabels.getOrElse(prefs.zingPlayMode) { "?" }} | Mic=${micPresetLabels.getOrElse(prefs.micPresetMode) { "?" }}")
    }

    override fun onDestroy() {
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
        binding.cbLabAlwaysOn.isChecked = prefs.alwaysOnVoiceEnabled
        binding.cbLabBargeIn.isChecked = prefs.bargeInPriorityListenEnabled
    }

    private fun bindListeners() {
        binding.btnLabClose.setOnClickListener { finish() }

        binding.btnLabResetDefault.setOnClickListener {
            prefs.zingPlayMode = 0
            prefs.micPresetMode = 0
            prefs.micAudioSourceOverride = 0
            prefs.micSensitivityPercent = 120
            prefs.alwaysOnVoiceEnabled = true
            prefs.bargeInPriorityListenEnabled = true
            ratings.clear()
            saveRatings()
            bindInitialState()
            appendLog("🔄 Đã đặt lại chuẩn gốc: Zing v3.53.52 + Mic v3.55.10 (120%).")
            Toast.makeText(this, "Đã reset về chuẩn v3.55.41", Toast.LENGTH_SHORT).show()
        }

        binding.rgZingMode.setOnCheckedChangeListener { _, checkedId ->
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
            LocalVoiceCommandRouter.testZingModeFromLab(this, mode, query) { msg ->
                mainHandler.post { appendLog("   $msg") }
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
            val src = when (checkedId) {
                binding.rbMicSrc0.id -> 0
                binding.rbMicSrc1.id -> 1
                binding.rbMicSrc2.id -> 2
                binding.rbMicSrc3.id -> 3
                else -> 0
            }
            prefs.micAudioSourceOverride = src
            appendLog("🔌 Nguồn Mic -> ${micSourceLabels[src]} (tự áp dụng khi mic mở lại)")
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

        binding.cbLabAlwaysOn.setOnCheckedChangeListener { _, checked ->
            prefs.alwaysOnVoiceEnabled = checked
            appendLog("🎙️ Nghe rảnh tay -> ${if (checked) "BẬT" else "TẮT"}")
        }

        binding.cbLabBargeIn.setOnCheckedChangeListener { _, checked ->
            prefs.bargeInPriorityListenEnabled = checked
            appendLog("🗣️ Ngắt lời (Barge-In) -> ${if (checked) "BẬT" else "TẮT"}")
        }

        binding.btnLabTestMic.setOnClickListener {
            if (isMicTesting) {
                stopLiveMicTest()
            } else {
                startLiveMicTest()
            }
        }

        binding.btnLabMicOk.setOnClickListener {
            val label = "Mic[${prefs.micPresetMode + 1}/${micSourceLabels.getOrElse(prefs.micAudioSourceOverride) { "" }}/${prefs.micSensitivityPercent}%]"
            ratings[label] = "✅ ĐÚNG"
            saveRatings()
            appendLog("✅ Đã đánh dấu: $label -> MIC NGON")
            Toast.makeText(this, "Đã lưu: $label ✅ ĐÚNG", Toast.LENGTH_SHORT).show()
        }

        binding.btnLabMicFail.setOnClickListener {
            val label = "Mic[${prefs.micPresetMode + 1}/${micSourceLabels.getOrElse(prefs.micAudioSourceOverride) { "" }}/${prefs.micSensitivityPercent}%]"
            ratings[label] = "❌ LỖI"
            saveRatings()
            appendLog("❌ Đã đánh dấu: $label -> MIC LỖI")
            Toast.makeText(this, "Đã lưu: $label ❌ LỖI", Toast.LENGTH_SHORT).show()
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
            appendLog("🔊 Đã gửi lệnh đọc thử TTS ra loa xe.")
        }

        binding.btnLabCheckPerms.setOnClickListener {
            val micOk = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            val overlayOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) Settings.canDrawOverlays(this) else true
            val accOk = OxproAccessibilityService.instance != null
            val notifOk = (OxproNotificationListenerService.instance != null)
            val report = "🛡️ Quyền: Mic=${if (micOk) "✅" else "❌"} | Overlay=${if (overlayOk) "✅" else "❌"} | Trợ năng=${if (accOk) "✅" else "❌"} | Thông báo=${if (notifOk) "✅" else "❌"}"
            appendLog(report)
            Toast.makeText(this, report, Toast.LENGTH_LONG).show()
        }

        binding.btnLabSendGemini.setOnClickListener {
            sendLabReportToGemini()
        }
    }

    private fun startLiveMicTest() {
        isMicTesting = true
        AlwaysOnVoiceWatcher.isMicTestModeActive = true
        binding.btnLabTestMic.text = "⏹ Dừng Test Mic"
        binding.tvLabMicLive.text = "🎤 Đang nghe trực tiếp... Anh nói thử 1 câu bất kỳ!"
        appendLog("🎤 Bắt đầu Test Mic trực tiếp (Mức ${prefs.micPresetMode + 1}, Nguồn ${micSourceLabels.getOrElse(prefs.micAudioSourceOverride) { "" }}, Độ nhạy ${prefs.micSensitivityPercent}%).")

        AlwaysOnVoiceWatcher.liveTestLevelListener = { _, rms, inSpeech ->
            mainHandler.post {
                if (isMicTesting) {
                    val tag = if (inSpeech) "🟢 ĐANG BẮT GIỌNG" else "⚪ Đang chờ"
                    binding.tvLabMicLive.text = "$tag | RMS=${rms.toInt()} | Độ nhạy=${prefs.micSensitivityPercent}%"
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
        sb.appendLine("- Zing MP3 đang chọn: ${zingModeLabels.getOrElse(prefs.zingPlayMode) { "Cách ${prefs.zingPlayMode + 1}" }}")
        sb.appendLine("- Mic đang chọn: ${micPresetLabels.getOrElse(prefs.micPresetMode) { "Mức ${prefs.micPresetMode + 1}" }} | Nguồn=${micSourceLabels.getOrElse(prefs.micAudioSourceOverride) { "Tự động" }} | Độ nhạy=${prefs.micSensitivityPercent}% | Rảnh tay=${prefs.alwaysOnVoiceEnabled} | BargeIn=${prefs.bargeInPriorityListenEnabled}")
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

    private fun appendLog(msg: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        logLines.add("[$time] $msg")
        if (logLines.size > 80) logLines.removeAt(0)
        binding.tvLabLog.text = logLines.joinToString("\n")
        binding.svLabLog.post { binding.svLabLog.fullScroll(android.view.View.FOCUS_DOWN) }
    }
}
