package com.fadil.obdhud.diagnostics

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.fadil.obdhud.BuildConfig
import com.fadil.obdhud.assistant.GeminiWebViewActivity
import com.fadil.obdhud.assistant.LocalVoiceCommandRouter
import com.fadil.obdhud.assistant.OnlineQuickLookupEngine
import com.fadil.obdhud.assistant.OxproSystemController
import com.fadil.obdhud.data.PrefsManager
import com.fadil.obdhud.obd.PidParser
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Hệ thống Tự kiểm thử, Kiểm tra kết quả sau mỗi lệnh, Phát hiện lỗi thực tế & Báo lỗi trực tiếp về Gemini:
 * - Bắt UncaughtException toàn cục, lưu nhật ký bền bỉ vào `filesDir/runtime_health.log` và xếp hàng gửi về Gemini khi mở lại app.
 * - Tự kích hoạt Safe Mode nếu app văng >= 3 lần liên tiếp trong 60 giây trên đầu Android RAM 2GB.
 * - Hậu kiểm mỗi lệnh giọng nói/điều khiển sau khi chạy: nếu ném ngoại lệ hoặc trả về lỗi/không thực hiện được -> tự động gửi báo lỗi trực tiếp về luồng Gemini đã đăng nhập trên WebView (`https://gemini.google.com/app/62156165b7813cfe`) để yêu cầu chỉnh sửa.
 * - Có bộ đệm offline (khi đi đèo mất sóng 4G) và chống gửi trùng (cooldown 10 phút/lỗi giống nhau).
 */
object RuntimeHealthMonitor {

    const val GEMINI_BUG_REPORT_URL = "https://gemini.google.com/app/62156165b7813cfe"

    private const val PREF_HEALTH = "fadil_runtime_health"
    private const val KEY_CRASH_TIMESTAMPS = "crash_timestamps_csv"
    private const val KEY_SAFE_MODE_ACTIVE = "safe_mode_active"
    private const val KEY_LAST_CRASH_SUMMARY = "last_crash_summary"
    private const val KEY_PENDING_BUG_REPORT = "pending_gemini_bug_report"
    private const val MAX_MEMORY_EVENTS = 80
    private const val MAX_LOG_FILE_BYTES = 120_000L
    private const val REPORT_DEDUP_COOLDOWN_MS = 10 * 60_000L

    private val FAILURE_PHRASES = listOf(
        "không thể",
        "chưa thể",
        "thất bại",
        "không mở được",
        "không tìm thấy",
        "chưa cài",
        "chưa bật",
        "chưa cấp quyền",
        "chưa đọc được",
        "chưa kết nối được",
        "lỗi khi",
        "gặp lỗi",
        "bị lỗi",
        "chưa hỗ trợ",
        "không hoạt động",
        "không khả dụng",
        "chưa phản hồi",
        "không thực hiện được"
    )

    private val HEALTHY_NON_ERROR_PHRASES = listOf(
        "không có lỗi",
        "chưa có lỗi",
        "chưa phát hiện lỗi",
        "không báo lỗi",
        "0 lỗi",
        "không phát hiện mã lỗi",
        "xe hoàn toàn bình thường"
    )

    data class HealthEvent(
        val timestampMs: Long,
        val category: String,
        val detail: String,
        val autoHealed: Boolean
    )

    private val recentEvents = CopyOnWriteArrayList<HealthEvent>()
    private val lastReportTimeBySig = ConcurrentHashMap<String, Long>()
    private val verifiedCmdOkCount = AtomicInteger(0)
    private val verifiedCmdFailCount = AtomicInteger(0)
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    @Volatile private var appContext: Context? = null
    @Volatile private var installed: Boolean = false

    fun installCrashHandler(context: Context) {
        appContext = context.applicationContext
        if (installed) return
        installed = true

        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                handleUncaughtCrash(context.applicationContext, thread, throwable)
            }
            prevHandler?.uncaughtException(thread, throwable)
        }
    }

    fun isSafeModeActive(context: Context): Boolean {
        return context.getSharedPreferences(PREF_HEALTH, Context.MODE_PRIVATE)
            .getBoolean(KEY_SAFE_MODE_ACTIVE, false)
    }

    fun clearSafeMode(context: Context) {
        context.getSharedPreferences(PREF_HEALTH, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SAFE_MODE_ACTIVE, false)
            .putString(KEY_CRASH_TIMESTAMPS, "")
            .apply()
        recordEvent("SAFE_MODE", "Người dùng đã tắt Chế độ An toàn", autoHealed = true)
    }

    fun recordEvent(category: String, detail: String, autoHealed: Boolean = true) {
        val now = System.currentTimeMillis()
        val ev = HealthEvent(now, category, detail.take(220), autoHealed)
        recentEvents.add(ev)
        while (recentEvents.size > MAX_MEMORY_EVENTS) {
            recentEvents.removeAt(0)
        }
        val ctx = appContext ?: return
        runCatching {
            appendLogLine(ctx, formatEventLine(ev))
        }
    }

    /**
     * Kiểm tra phản hồi sau khi thực thi một lệnh xem lệnh đó có chạy thất bại / thiếu điều kiện hay không.
     * Trả về `true` nếu phát hiện lỗi thực thi cần báo về Gemini để chỉnh sửa.
     */
    fun isCommandFailureReply(reply: String): Boolean {
        val trimmed = reply.trim()
        if (trimmed.isEmpty()) return true
        val low = trimmed.lowercase(Locale("vi", "VN"))
        if (HEALTHY_NON_ERROR_PHRASES.any { low.contains(it) }) return false
        return FAILURE_PHRASES.any { low.contains(it) }
    }

    /**
     * Hậu kiểm mỗi lệnh vừa chạy: ghi nhận ĐẠT hoặc LỖI; nếu LỖI sẽ tự động báo trực tiếp về Gemini WebView.
     */
    fun recordCommandVerification(
        context: Context,
        rawCommand: String,
        normalizedCommand: String,
        success: Boolean,
        detail: String,
        autoReportOnFail: Boolean = true
    ) {
        if (success) {
            verifiedCmdOkCount.incrementAndGet()
            return
        }
        verifiedCmdFailCount.incrementAndGet()
        val safeCmd = rawCommand.trim().take(120)
        val safeNorm = normalizedCommand.trim().take(120)
        val safeDetail = detail.trim().take(260)
        recordEvent("CMD_VERIFY_FAIL", "Lệnh='$safeCmd' -> $safeDetail", autoHealed = false)
        if (autoReportOnFail) {
            reportErrorToGemini(
                context = context,
                category = "CMD_EXEC_FAIL",
                source = safeCmd,
                detail = "Chuẩn hóa: $safeNorm\nKết quả lỗi: $safeDetail",
                forceSend = false
            )
        }
    }

    /**
     * Gửi báo lỗi trực tiếp về luồng chat Gemini (`https://gemini.google.com/app/62156165b7813cfe`)
     * thông qua WebView trợ lý đã đăng nhập sẵn tài khoản Google.
     * - Nếu đang mất mạng (đi đèo): tự xếp hàng vào SharedPreferences để gửi bù ngay khi có mạng.
     * - Nếu cùng 1 lỗi lặp lại trong 10 phút: tự chặn spam (trừ khi người dùng bấm gửi thủ công `forceSend = true`).
     */
    fun reportErrorToGemini(
        context: Context,
        category: String,
        source: String,
        detail: String,
        forceSend: Boolean = false
    ): Boolean {
        val appCtx = context.applicationContext
        val now = System.currentTimeMillis()
        val sig = "$category|${source.take(60)}|${detail.take(80)}"
        if (!forceSend) {
            val prevMs = lastReportTimeBySig[sig] ?: 0L
            if (now - prevMs < REPORT_DEDUP_COOLDOWN_MS) {
                return false
            }
        }
        lastReportTimeBySig[sig] = now

        val prompt = buildGeminiBugReportPrompt(appCtx, category, source, detail)
        val sp = appCtx.getSharedPreferences(PREF_HEALTH, Context.MODE_PRIVATE)
        sp.edit().putString(KEY_PENDING_BUG_REPORT, prompt).apply()

        if (!OnlineQuickLookupEngine.isOnline(appCtx)) {
            recordEvent("GEMINI_BUG_QUEUE", "Đang offline, đã lưu báo lỗi [$category] chờ có mạng gửi về Gemini", autoHealed = true)
            return false
        }

        launchGeminiBugReportWebView(appCtx, prompt, autoReturn = !forceSend)
        return true
    }

    /**
     * Gửi bù báo lỗi crash phiên trước hoặc lỗi phát sinh lúc đi đèo mất mạng ngay khi có internet.
     */
    fun flushPendingBugReportsIfOnline(context: Context): Boolean {
        val appCtx = context.applicationContext
        val sp = appCtx.getSharedPreferences(PREF_HEALTH, Context.MODE_PRIVATE)
        val pending = sp.getString(KEY_PENDING_BUG_REPORT, null)?.trim().orEmpty()
        if (pending.isBlank()) return false
        if (!OnlineQuickLookupEngine.isOnline(appCtx)) return false
        launchGeminiBugReportWebView(appCtx, pending, autoReturn = true)
        return true
    }

    fun markBugReportSent(context: Context) {
        val appCtx = context.applicationContext
        appCtx.getSharedPreferences(PREF_HEALTH, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_PENDING_BUG_REPORT)
            .apply()
        recordEvent("GEMINI_BUG_SENT", "Đã gửi báo lỗi trực tiếp về luồng Gemini chỉnh sửa", autoHealed = true)
    }

    private fun launchGeminiBugReportWebView(context: Context, prompt: String, autoReturn: Boolean) {
        mainHandler.post {
            runCatching {
                val intent = Intent(context, GeminiWebViewActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    putExtra(GeminiWebViewActivity.EXTRA_BUG_REPORT_URL, GEMINI_BUG_REPORT_URL)
                    putExtra(GeminiWebViewActivity.EXTRA_BUG_REPORT_PROMPT, prompt)
                    putExtra(GeminiWebViewActivity.EXTRA_BUG_REPORT_AUTO_RETURN, autoReturn)
                }
                context.startActivity(intent)
            }.onFailure { err ->
                recordEvent("GEMINI_BUG_OPEN_ERR", "Không mở được WebView báo lỗi: ${err.message}", autoHealed = false)
            }
        }
    }

    fun buildGeminiBugReportPrompt(
        context: Context,
        category: String,
        source: String,
        detail: String
    ): String {
        val sb = StringBuilder()
        sb.appendLine("[BÁO LỖI THỰC TẾ TỪ APP FADIL-HUD-DNT]")
        sb.appendLine("• Phiên bản: v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE})")
        sb.appendLine("• Thiết bị: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT})")
        sb.appendLine("• RAM trống: ${getAvailableRamMb(context)}MB | Thời điểm: ${formatTime(System.currentTimeMillis())}")
        sb.appendLine("• Loại lỗi: $category")
        sb.appendLine("• Lệnh / Nguồn phát sinh: ${source.trim().take(160)}")
        sb.appendLine("• Chi tiết lỗi / Phản hồi:")
        sb.appendLine(detail.trim().take(900))
        val recentTail = recentEvents.takeLast(3)
        if (recentTail.isNotEmpty()) {
            sb.appendLine("• Nhật ký gần nhất:")
            recentTail.forEach { sb.appendLine("  - ${formatEventLine(it)}") }
        }
        sb.append("Hãy kiểm tra nguyên nhân gốc trong mã nguồn Fadil-HUD-DNT, sửa triệt để lỗi này và tăng phiên bản +0.01 để đóng gói lại giúp mình.")
        return sb.toString().trim()
    }

    private fun handleUncaughtCrash(context: Context, thread: Thread, throwable: Throwable) {
        val now = System.currentTimeMillis()
        val sp = context.getSharedPreferences(PREF_HEALTH, Context.MODE_PRIVATE)
        val prevCsv = sp.getString(KEY_CRASH_TIMESTAMPS, "").orEmpty()
        val recentCrashes = prevCsv.split(",")
            .mapNotNull { it.trim().toLongOrNull() }
            .filter { now - it <= 60_000L } + now

        val enterSafeMode = recentCrashes.size >= 3
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val traceShort = sw.toString().lines().take(12).joinToString("\n")
        val summary = "${formatTime(now)} [${thread.name}] ${throwable.javaClass.simpleName}: ${throwable.message.orEmpty()}"
        val crashPrompt = buildGeminiBugReportPrompt(
            context = context,
            category = "UNCAUGHT_CRASH",
            source = "Thread=${thread.name} (safeMode=$enterSafeMode)",
            detail = "$summary\n$traceShort"
        )

        sp.edit()
            .putString(KEY_CRASH_TIMESTAMPS, recentCrashes.joinToString(","))
            .putBoolean(KEY_SAFE_MODE_ACTIVE, enterSafeMode || sp.getBoolean(KEY_SAFE_MODE_ACTIVE, false))
            .putString(KEY_LAST_CRASH_SUMMARY, "$summary\n$traceShort")
            .putString(KEY_PENDING_BUG_REPORT, crashPrompt)
            .apply()

        if (enterSafeMode) {
            runCatching {
                val prefs = PrefsManager(context)
                prefs.adaptiveAgc2Enabled = false
            }
        }

        appendLogLine(
            context,
            "=== CRASH $summary (safeMode=$enterSafeMode, freeRam=${getAvailableRamMb(context)}MB) ===\n$traceShort"
        )
    }

    fun clearLogs(context: Context) {
        recentEvents.clear()
        lastReportTimeBySig.clear()
        verifiedCmdOkCount.set(0)
        verifiedCmdFailCount.set(0)
        runCatching {
            File(context.filesDir, "runtime_health.log").delete()
            context.getSharedPreferences(PREF_HEALTH, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_LAST_CRASH_SUMMARY)
                .remove(KEY_PENDING_BUG_REPORT)
                .apply()
        }
    }

    /**
     * Chạy bộ tự kiểm thử trực tiếp trên chính đầu Android / xe thật (chạy trên background thread).
     */
    fun runInAppSelfDiagnostics(context: Context): String {
        val appCtx = context.applicationContext
        val sb = StringBuilder()
        val nowStr = formatTime(System.currentTimeMillis())
        sb.appendLine("🩺 BÁO CÁO TỰ KIỂM TRA FADIL-HUD-DNT")
        sb.appendLine("Phiên bản: v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE})")
        sb.appendLine("Thiết bị: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT})")
        sb.appendLine("Thời điểm: $nowStr")
        sb.appendLine("Kênh báo lỗi tự động: $GEMINI_BUG_REPORT_URL")
        sb.appendLine()

        var passCount = 0
        var failCount = 0
        fun check(title: String, ok: Boolean, detail: String) {
            if (ok) passCount++ else failCount++
            val icon = if (ok) "✅" else "❌"
            sb.appendLine("$icon $title: $detail")
        }

        // 1. Quyền hệ thống cốt lõi
        val hasMic = ContextCompat.checkSelfPermission(appCtx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val hasOverlay = Settings.canDrawOverlays(appCtx)
        val hasAcc = OxproSystemController.isAccessibilityEnabled(appCtx)
        val hasWriteSettings = Settings.System.canWrite(appCtx)
        check("Quyền Micro", hasMic, if (hasMic) "Đã cấp" else "Chưa cấp (không nghe lệnh)")
        check("Quyền Cửa sổ nổi HUD", hasOverlay, if (hasOverlay) "Đã cấp" else "Chưa cấp (không hiện HUD nổi)")
        check("Trợ năng OXPRO", hasAcc, if (hasAcc) "Đang bật" else "Chưa bật (hạn chế đóng app/tắt màn)")
        check("Chỉnh độ sáng hệ thống", hasWriteSettings, if (hasWriteSettings) "Đã cấp" else "Chưa cấp")

        // 2. Tình trạng RAM thực tế trên đầu Android
        val am = appCtx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        val availMb = memInfo.availMem / (1024L * 1024L)
        val totalMb = memInfo.totalMem / (1024L * 1024L)
        val ramOk = !memInfo.lowMemory && availMb >= 180L
        check("Bộ nhớ RAM", ramOk, "Trống ${availMb}MB / ${totalMb}MB" + if (memInfo.lowMemory) " (Cảnh báo thiếu RAM!)" else "")

        // 3. Test phần cứng Micro thật (150ms mẫu thực tế)
        if (hasMic) {
            val micDiag = probeRealMicHardware()
            check("Phần cứng Micro thật", micDiag.first, micDiag.second)
        } else {
            check("Phần cứng Micro thật", false, "Bỏ qua do chưa cấp quyền Micro")
        }

        // 4. Tự kiểm tra bộ phân tích OBD2 (Fadil + ISO-9141 + lọc nhiễu ELM327 v2.1)
        val obdFadilOk = PidParser.parseCoolantTemp("41 05 82") == 90 && PidParser.parseRpm("41 0C 0B B8") == 750
        val obdIsoOk = PidParser.parseCoolantTemp("BUS INIT: ...OK\r\n41 05 82") == 90
        val obdGlitchRejected = PidParser.parseCoolantTemp("41 05 FF") == null && PidParser.parseSpeed("41 0D FF") == null
        check("Logic OBD2 (Fadil/ISO/ELM2.1)", obdFadilOk && obdIsoOk && obdGlitchRejected,
            if (obdFadilOk && obdIsoOk && obdGlitchRejected) "Chuẩn 3/3 (nhận ISO-9141, chặn 0xFF)" else "Phát hiện sai lệch parser!")

        // 5. Tự kiểm tra bộ lọc ASR & tự sửa câu nói nhầm/ngọng
        val t1 = LocalVoiceCommandRouter.normalizeVietnameseAsrTypos("mở youtube à nhầm mở zing mp3").lowercase(Locale("vi", "VN"))
        val t2 = LocalVoiceCommandRouter.normalizeVietnameseAsrTypos("tăng âm lường lên").lowercase(Locale("vi", "VN"))
        val t3 = LocalVoiceCommandRouter.normalizeVietnameseAsrTypos("zoom to lên").lowercase(Locale("vi", "VN"))
        val t4 = LocalVoiceCommandRouter.normalizeVietnameseAsrTypos("a".repeat(600))
        val asrOk = t1.contains("zing mp3") && !t1.contains("youtube") && t2.contains("âm lượng") && t3 == "zoom to lên" && t4.length <= 320
        check("Logic Giọng nói & Chống fuzz", asrOk,
            if (asrOk) "Chuẩn 4/4 (tự sửa câu, giữ zoom, cắt chuỗi dài)" else "Sai lệch chuẩn hóa ASR!")

        // 6. Hậu kiểm lệnh thực tế trong phiên chạy
        val cmdOk = verifiedCmdOkCount.get()
        val cmdFail = verifiedCmdFailCount.get()
        check("Hậu kiểm lệnh thực thi", cmdFail == 0, "Đạt $cmdOk lệnh / Lỗi $cmdFail lệnh (tự báo Gemini khi lỗi)")

        // 7. Trạng thái Safe Mode & Crash gần nhất
        val safeMode = isSafeModeActive(appCtx)
        check("Chế độ an toàn (Safe Mode)", !safeMode, if (safeMode) "ĐANG BẬT do app từng văng lặp!" else "Bình thường (ổn định)")

        sb.appendLine()
        sb.appendLine("Tổng kết tự kiểm tra: $passCount đạt / $failCount cần lưu ý")

        // Đính kèm lỗi thực tế gần nhất (nếu có)
        val sp = appCtx.getSharedPreferences(PREF_HEALTH, Context.MODE_PRIVATE)
        val lastCrash = sp.getString(KEY_LAST_CRASH_SUMMARY, null)
        if (!lastCrash.isNullOrBlank()) {
            sb.appendLine()
            sb.appendLine("⚠️ LỖI VĂNG APP GẦN NHẤT:")
            sb.appendLine(lastCrash)
        }
        val hasPending = !sp.getString(KEY_PENDING_BUG_REPORT, null).isNullOrBlank()
        if (hasPending) {
            sb.appendLine()
            sb.appendLine("⏳ Đang có báo lỗi xếp hàng chờ gửi về Gemini khi có mạng.")
        }

        val recent = recentEvents.takeLast(12)
        if (recent.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("📋 SỰ KIỆN TỰ PHỤC HỒI & HẬU KIỂM GẦN ĐÂY (${recent.size}):")
            for (e in recent) {
                sb.appendLine("• ${formatEventLine(e)}")
            }
        } else {
            val fileTail = readPersistedLogTail(appCtx, 8)
            if (fileTail.isNotEmpty()) {
                sb.appendLine()
                sb.appendLine("📋 NHẬT KÝ ĐÃ LƯU GẦN ĐÂY:")
                fileTail.forEach { sb.appendLine("• $it") }
            }
        }
        return sb.toString().trim()
    }

    private fun probeRealMicHardware(): Pair<Boolean, String> {
        val sampleRate = 16_000
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) return false to "Thiết bị không hỗ trợ ghi âm 16kHz"
        val sources = listOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION to "VOICE_RECOGNITION",
            MediaRecorder.AudioSource.MIC to "MIC"
        )
        for ((src, name) in sources) {
            var rec: AudioRecord? = null
            try {
                rec = AudioRecord(src, sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 2)
                if (rec.state != AudioRecord.STATE_INITIALIZED) continue
                rec.startRecording()
                val buf = ShortArray(2048)
                val read = rec.read(buf, 0, buf.size)
                if (read > 0) {
                    var sumSq = 0.0
                    var clipped = 0
                    for (i in 0 until read) {
                        val v = buf[i].toInt()
                        if (abs(v) >= 30000) clipped++
                        sumSq += v.toDouble() * v.toDouble()
                    }
                    val rms = sqrt(sumSq / read).toInt()
                    val clipPct = (clipped * 100) / read
                    return when {
                        rms == 0 -> false to "Nguồn $name trả về toàn số 0 (có thể app khác đang chiếm mic)"
                        clipPct >= 25 -> false to "Nguồn $name bị rè/vỡ sóng ($clipPct% mẫu clipping, RMS=$rms)"
                        else -> true to "Tốt ($name, RMS nền=$rms, clipping=$clipPct%)"
                    }
                }
            } catch (_: Throwable) {
                // Thử nguồn kế tiếp
            } finally {
                runCatching { rec?.stop() }
                runCatching { rec?.release() }
            }
        }
        return false to "Không khởi tạo được AudioRecord (mic đang bị app khác chiếm)"
    }

    private fun getAvailableRamMb(context: Context): Long {
        return runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return 0L
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            mi.availMem / (1024L * 1024L)
        }.getOrDefault(0L)
    }

    private fun formatTime(ms: Long): String =
        SimpleDateFormat("dd/MM HH:mm:ss", Locale.US).format(Date(ms))

    private fun formatEventLine(ev: HealthEvent): String {
        val tag = if (ev.autoHealed) "AUTO-FIX" else "WARN"
        return "${formatTime(ev.timestampMs)} [$tag:${ev.category}] ${ev.detail}"
    }

    private fun appendLogLine(context: Context, line: String) {
        val file = File(context.filesDir, "runtime_health.log")
        if (file.exists() && file.length() > MAX_LOG_FILE_BYTES) {
            val kept = file.readLines().takeLast(120)
            file.writeText(kept.joinToString("\n") + "\n")
        }
        file.appendText(line + "\n")
    }

    private fun readPersistedLogTail(context: Context, maxLines: Int): List<String> {
        return runCatching {
            val file = File(context.filesDir, "runtime_health.log")
            if (!file.exists()) emptyList() else file.readLines().takeLast(maxLines)
        }.getOrDefault(emptyList())
    }
}
