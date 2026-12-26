package com.fadil.obdhud.assistant

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tự động tải 1 lần duy nhất (khi có Wi-Fi/4G) bộ 3 mô hình AI ONNX trên xe:
 * 1. Silero VAD (~2 MB): lọc giọng người thật vs tiếng ồn đường/nhạc nền & ngắt lời kiểu Gemini Live.
 * 2. 3D-Speaker CAM++ (~28 MB): trích xuất vân giọng nói 192 chiều tối ưu cho giọng châu Á/Việt Nam.
 * 3. Zipformer Vi 68M INT8 (~60 MB tải về, huấn luyện trên 70.000 giờ tiếng Việt): nhận dạng giọng nói
 *    địa phương, giọng khó nghe và tiếng ồn cabin vượt trội so với bản 30M (6.000 giờ), 100% offline.
 * Lưu bền vững trong `filesDir/voice_models/` để chạy 100% offline vĩnh viễn sau khi tải xong.
 */
object VoiceModelDownloader {

    private const val SILERO_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx"
    private const val CAMPPLUS_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx"

    // Bản nâng cấp Zipformer Vi 68M INT8 (70.000 giờ tiếng Việt - k2-fsa/sherpa-onnx chính thức)
    private const val VI_ASR_68M_ARCHIVE_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-zipformer-vi-int8-2025-04-20.tar.bz2"

    private const val MIN_SILERO_BYTES = 1_000_000L
    private const val MIN_CAMPPLUS_BYTES = 20_000_000L
    private const val MIN_ASR_68M_ARCHIVE_BYTES = 45_000_000L
    private const val MIN_ASR_68M_ENC_BYTES = 50_000_000L
    private const val MIN_ASR_30M_ENC_BYTES = 15_000_000L
    private const val MIN_ASR_DEC_BYTES = 2_000_000L
    private const val MIN_ASR_JOIN_BYTES = 500_000L
    private const val MIN_ASR_TOK_BYTES = 5_000L

    data class ModelStatus(
        val sileroReady: Boolean = false,
        val camPlusReady: Boolean = false,
        val asrReady: Boolean = false,
        val asr68mReady: Boolean = false,
        val downloading: Boolean = false,
        val progressText: String = "",
        val lastError: String = ""
    ) {
        val voiceIdReady: Boolean get() = sileroReady && camPlusReady
        val allReady: Boolean get() = sileroReady && camPlusReady && asr68mReady
    }

    private val _status = MutableStateFlow(ModelStatus())
    val status: StateFlow<ModelStatus> = _status.asStateFlow()
    private val isDownloading = AtomicBoolean(false)
    // Scope chạy nền độc lập để không bao giờ bị hủy ngang khi người dùng đóng màn hình Cài đặt
    private val downloaderScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun modelDir(context: Context): File = File(context.filesDir, "voice_models").apply { mkdirs() }
    fun sileroFile(context: Context): File = File(modelDir(context), "silero_vad.onnx")
    fun camPlusFile(context: Context): File = File(modelDir(context), "campplus_sv.onnx")
    fun viAsr68mDir(context: Context): File = File(modelDir(context), "vi_asr_68m").apply { mkdirs() }
    fun viAsrLegacy30mDir(context: Context): File = File(modelDir(context), "vi_asr")

    /**
     * Trả về thư mục ASR đang hoạt động: ưu tiên bản 68M (70.000h),
     * tự động giữ bản 30M cũ làm dự phòng trong lúc đang chờ mạng tải bản 68M.
     */
    fun activeViAsrDir(context: Context): File {
        return if (isViAsr68mReady(context)) viAsr68mDir(context) else viAsrLegacy30mDir(context)
    }

    fun viAsrDir(context: Context): File = activeViAsrDir(context)

    fun isViAsr68mReady(context: Context): Boolean {
        val dir = viAsr68mDir(context)
        return isValidFile(File(dir, "encoder.int8.onnx"), MIN_ASR_68M_ENC_BYTES) &&
            isValidFile(File(dir, "decoder.onnx"), MIN_ASR_DEC_BYTES) &&
            isValidFile(File(dir, "joiner.int8.onnx"), MIN_ASR_JOIN_BYTES) &&
            isValidFile(File(dir, "tokens.txt"), MIN_ASR_TOK_BYTES)
    }

    private fun isViAsrLegacy30mReady(context: Context): Boolean {
        val dir = viAsrLegacy30mDir(context)
        if (!dir.exists()) return false
        return isValidFile(File(dir, "encoder.int8.onnx"), MIN_ASR_30M_ENC_BYTES) &&
            isValidFile(File(dir, "decoder.onnx"), MIN_ASR_DEC_BYTES) &&
            isValidFile(File(dir, "joiner.int8.onnx"), MIN_ASR_JOIN_BYTES) &&
            isValidFile(File(dir, "tokens.txt"), MIN_ASR_TOK_BYTES)
    }

    fun refreshStatus(context: Context): ModelStatus {
        val sileroOk = isValidFile(sileroFile(context), MIN_SILERO_BYTES)
        val camOk = isValidFile(camPlusFile(context), MIN_CAMPPLUS_BYTES)
        val asr68Ok = isViAsr68mReady(context)
        val asr30Ok = !asr68Ok && isViAsrLegacy30mReady(context)
        val asrAnyOk = asr68Ok || asr30Ok
        val cur = _status.value
        val allOk = sileroOk && camOk && asr68Ok
        val updated = cur.copy(
            sileroReady = sileroOk,
            camPlusReady = camOk,
            asrReady = asrAnyOk,
            asr68mReady = asr68Ok,
            lastError = if (allOk) "" else cur.lastError,
            progressText = when {
                cur.downloading -> cur.progressText
                allOk -> "Đang dùng bản AI mới nhất (Zipformer Vi 68M • 70.000h + Silero VAD + CAM++)"
                sileroOk && camOk && asr30Ok -> "Đang dùng Zipformer 30M • Chờ mạng nâng cấp bản 68M (~60 MB)"
                asr68Ok -> "Đã lên Zipformer Vi 68M • Chờ tải bổ sung Silero VAD / CAM++"
                sileroOk && camOk -> "Đã có Silero VAD + CAM++ • Chờ mạng tải Zipformer Vi 68M (~60 MB)"
                sileroOk -> "Đã có Silero VAD • Chờ mạng tải CAM++ & Zipformer Vi 68M"
                else -> "Đang dùng DSP nhẹ • Tự tải bộ 3 AI ONNX bản 68M (~90 MB) khi có mạng"
            }
        )
        _status.value = updated
        return updated
    }

    fun ensureModelsAsync(
        context: Context,
        scope: CoroutineScope,
        onModelsUpdated: () -> Unit = {}
    ) {
        val appCtx = context.applicationContext
        val st = refreshStatus(appCtx)
        if (st.allReady) {
            cleanupLegacy30mIfUnused(appCtx)
            onModelsUpdated()
            return
        }
        if (!isOnline(appCtx)) {
            _status.value = _status.value.copy(lastError = "Chưa có kết nối mạng (Wi-Fi/4G)")
            return
        }
        if (!isDownloading.compareAndSet(false, true)) return

        downloaderScope.launch {
            var errMsg = ""
            try {
                _status.value = _status.value.copy(downloading = true, lastError = "")
                if (!isValidFile(sileroFile(appCtx), MIN_SILERO_BYTES)) {
                    _status.value = _status.value.copy(downloading = true, progressText = "Đang tải Silero VAD (2 MB)...")
                    val ok = downloadAtomic(SILERO_URL, sileroFile(appCtx), MIN_SILERO_BYTES) { pct ->
                        _status.value = _status.value.copy(downloading = true, progressText = "Đang tải Silero VAD: $pct%")
                    }
                    if (!ok) errMsg = "Không tải được Silero VAD (mạng yếu hoặc đứt kết nối)"
                }
                if (!isValidFile(camPlusFile(appCtx), MIN_CAMPPLUS_BYTES)) {
                    _status.value = _status.value.copy(downloading = true, progressText = "Đang tải AI vân giọng CAM++ (28 MB)...")
                    val ok = downloadAtomic(CAMPPLUS_URL, camPlusFile(appCtx), MIN_CAMPPLUS_BYTES) { pct ->
                        _status.value = _status.value.copy(downloading = true, progressText = "Đang tải AI CAM++: $pct%")
                    }
                    if (!ok && errMsg.isBlank()) errMsg = "Không tải được CAM++ (mạng yếu hoặc đứt kết nối)"
                    // Kích hoạt nóng ngay Silero + CAM++ trước khi tải tiếp Zipformer 68M
                    if (ok) onModelsUpdated()
                }
                if (!isViAsr68mReady(appCtx)) {
                    val archiveFile = File(modelDir(appCtx), "zipformer_vi_68m.tar.bz2")
                    _status.value = _status.value.copy(
                        downloading = true,
                        progressText = "Đang tải Zipformer Vi 68M (70.000h • ~60 MB)..."
                    )
                    val okDownload = downloadAtomic(
                        VI_ASR_68M_ARCHIVE_URL,
                        archiveFile,
                        MIN_ASR_68M_ARCHIVE_BYTES
                    ) { pct ->
                        _status.value = _status.value.copy(
                            downloading = true,
                            progressText = "Đang tải Zipformer Vi 68M (70.000h): $pct%"
                        )
                    }
                    if (okDownload) {
                        _status.value = _status.value.copy(
                            downloading = true,
                            progressText = "Đang giải nén Zipformer Vi 68M..."
                        )
                        val extracted = extractZipformer68mArchive(archiveFile, viAsr68mDir(appCtx))
                        runCatching { archiveFile.delete() }
                        if (extracted && isViAsr68mReady(appCtx)) {
                            cleanupLegacy30mIfUnused(appCtx)
                        } else {
                            errMsg = "Giải nén gói Zipformer 68M chưa hoàn tất (kiểm tra dung lượng trống >150 MB)"
                        }
                    } else {
                        runCatching { archiveFile.delete() }
                        errMsg = "Tải gói Zipformer 68M bị gián đoạn — hãy thử lại khi mạng ổn định"
                    }
                }
            } catch (t: Throwable) {
                errMsg = "Lỗi tải gói AI: ${t.message ?: t.javaClass.simpleName}"
            } finally {
                isDownloading.set(false)
                _status.value = _status.value.copy(downloading = false, lastError = errMsg)
                val finalSt = refreshStatus(appCtx)
                if (finalSt.sileroReady || finalSt.camPlusReady || finalSt.asrReady) {
                    onModelsUpdated()
                }
            }
        }
    }

    /**
     * Giải nén gói `sherpa-onnx-zipformer-vi-int8-2025-04-20.tar.bz2` trực tiếp ra 4 file chuẩn:
     * `encoder.int8.onnx`, `decoder.onnx`, `joiner.int8.onnx`, `tokens.txt` (ghi atomic qua `.part`).
     */
    private fun extractZipformer68mArchive(archiveFile: File, targetDir: File): Boolean {
        if (!archiveFile.exists()) return false
        targetDir.mkdirs()
        return runCatching {
            val buf = ByteArray(32 * 1024)
            // decompressConcatenated = true để hỗ trợ cả file .tar.bz2 nén đa luồng (pbzip2/lbzip2)
            TarArchiveInputStream(
                BZip2CompressorInputStream(
                    BufferedInputStream(FileInputStream(archiveFile), 64 * 1024),
                    true
                )
            ).use { tar ->
                while (true) {
                    val entry = tar.nextTarEntry ?: break
                    if (entry.isDirectory) continue
                    val baseName = entry.name.substringAfterLast('/')
                    val destName = when {
                        baseName.startsWith("encoder") && baseName.endsWith(".int8.onnx") -> "encoder.int8.onnx"
                        baseName.startsWith("decoder") && baseName.endsWith(".onnx") && !baseName.endsWith(".int8.onnx") -> "decoder.onnx"
                        baseName.startsWith("joiner") && baseName.endsWith(".int8.onnx") -> "joiner.int8.onnx"
                        baseName == "tokens.txt" -> "tokens.txt"
                        else -> null
                    } ?: continue

                    val target = File(targetDir, destName)
                    val part = File(targetDir, "$destName.part")
                    FileOutputStream(part).use { out ->
                        while (true) {
                            val n = tar.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                        }
                        out.flush()
                    }
                    if (target.exists()) target.delete()
                    part.renameTo(target)
                }
            }
            true
        }.getOrDefault(false)
    }

    /**
     * Dọn thư mục `vi_asr` (bản 30M cũ ~32 MB) sau khi bản 68M đã sẵn sàng để tiết kiệm bộ nhớ đầu Android.
     */
    private fun cleanupLegacy30mIfUnused(context: Context) {
        if (!isViAsr68mReady(context)) return
        val legacyDir = viAsrLegacy30mDir(context)
        if (legacyDir.exists()) {
            runCatching { legacyDir.deleteRecursively() }
        }
    }

    private fun downloadAtomic(
        urlStr: String,
        target: File,
        minBytes: Long,
        onProgress: (Int) -> Unit
    ): Boolean {
        val part = File(target.parentFile, "${target.name}.part")
        var conn: HttpURLConnection? = null
        try {
            var currentUrl = urlStr
            var redirects = 0
            while (redirects < 8) {
                val c = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 20_000
                    readTimeout = 60_000
                    instanceFollowRedirects = false
                    setRequestProperty("User-Agent", "Fadil-HUD-DNT/3.32")
                }
                val code = c.responseCode
                if (code in 300..399) {
                    val loc = c.getHeaderField("Location")
                    c.disconnect()
                    if (loc.isNullOrBlank()) return false
                    currentUrl = if (loc.startsWith("http")) loc else URL(URL(currentUrl), loc).toString()
                    redirects++
                } else {
                    conn = c
                    break
                }
            }
            val activeConn = conn ?: return false
            if (activeConn.responseCode !in 200..299) return false

            val totalLen = activeConn.contentLengthLong
            var downloaded = 0L
            var lastPct = -1
            activeConn.inputStream.use { input ->
                FileOutputStream(part).use { out ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        downloaded += n
                        if (totalLen > 0L) {
                            val pct = ((downloaded * 100L) / totalLen).toInt().coerceIn(0, 100)
                            if (pct != lastPct && pct % 2 == 0) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                    out.flush()
                }
            }

            if (downloaded < minBytes || (totalLen > 0L && downloaded < totalLen)) {
                part.delete()
                return false
            }
            if (target.exists()) target.delete()
            return part.renameTo(target)
        } catch (_: Throwable) {
            runCatching { part.delete() }
            return false
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun isValidFile(file: File, minBytes: Long): Boolean {
        return file.exists() && file.isFile && file.length() >= minBytes
    }

    private fun isOnline(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}
