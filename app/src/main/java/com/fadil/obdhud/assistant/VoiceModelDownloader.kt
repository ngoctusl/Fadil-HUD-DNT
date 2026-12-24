package com.fadil.obdhud.assistant

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tự động tải 1 lần duy nhất (khi có Wi-Fi/4G) bộ 3 mô hình AI ONNX trên xe:
 * 1. Silero VAD (~2 MB): lọc giọng người thật vs tiếng ồn đường/nhạc nền & ngắt lời kiểu Gemini Live.
 * 2. 3D-Speaker CAM++ (~28 MB): trích xuất vân giọng nói 192 chiều tối ưu cho giọng châu Á/Việt Nam.
 * 3. Zipformer Vi 30M INT8 (~32 MB): nhận dạng tiếng Việt trọn câu 100% offline ngay trên cùng luồng mic.
 * Lưu bền vững trong `filesDir/voice_models/` để chạy 100% offline vĩnh viễn sau khi tải xong.
 */
object VoiceModelDownloader {

    private const val SILERO_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx"
    private const val CAMPPLUS_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx"

    private const val VI_ASR_BASE =
        "https://huggingface.co/csukuangfj2/sherpa-onnx-zipformer-vi-30M-int8-2026-02-09/resolve/main"
    private const val VI_ASR_ENCODER_URL = "$VI_ASR_BASE/encoder.int8.onnx"
    private const val VI_ASR_DECODER_URL = "$VI_ASR_BASE/decoder.onnx"
    private const val VI_ASR_JOINER_URL = "$VI_ASR_BASE/joiner.int8.onnx"
    private const val VI_ASR_TOKENS_URL = "$VI_ASR_BASE/tokens.txt"

    private const val MIN_SILERO_BYTES = 1_000_000L
    private const val MIN_CAMPPLUS_BYTES = 20_000_000L
    private const val MIN_ASR_ENC_BYTES = 15_000_000L
    private const val MIN_ASR_DEC_BYTES = 2_000_000L
    private const val MIN_ASR_JOIN_BYTES = 500_000L
    private const val MIN_ASR_TOK_BYTES = 5_000L

    data class ModelStatus(
        val sileroReady: Boolean = false,
        val camPlusReady: Boolean = false,
        val asrReady: Boolean = false,
        val downloading: Boolean = false,
        val progressText: String = ""
    ) {
        val voiceIdReady: Boolean get() = sileroReady && camPlusReady
        val allReady: Boolean get() = sileroReady && camPlusReady && asrReady
    }

    private val _status = MutableStateFlow(ModelStatus())
    val status: StateFlow<ModelStatus> = _status.asStateFlow()
    private val isDownloading = AtomicBoolean(false)

    fun modelDir(context: Context): File = File(context.filesDir, "voice_models").apply { mkdirs() }
    fun sileroFile(context: Context): File = File(modelDir(context), "silero_vad.onnx")
    fun camPlusFile(context: Context): File = File(modelDir(context), "campplus_sv.onnx")
    fun viAsrDir(context: Context): File = File(modelDir(context), "vi_asr").apply { mkdirs() }

    private fun isViAsrReady(context: Context): Boolean {
        val dir = viAsrDir(context)
        return isValidFile(File(dir, "encoder.int8.onnx"), MIN_ASR_ENC_BYTES) &&
            isValidFile(File(dir, "decoder.onnx"), MIN_ASR_DEC_BYTES) &&
            isValidFile(File(dir, "joiner.int8.onnx"), MIN_ASR_JOIN_BYTES) &&
            isValidFile(File(dir, "tokens.txt"), MIN_ASR_TOK_BYTES)
    }

    fun refreshStatus(context: Context): ModelStatus {
        val sileroOk = isValidFile(sileroFile(context), MIN_SILERO_BYTES)
        val camOk = isValidFile(camPlusFile(context), MIN_CAMPPLUS_BYTES)
        val asrOk = isViAsrReady(context)
        val cur = _status.value
        val updated = cur.copy(
            sileroReady = sileroOk,
            camPlusReady = camOk,
            asrReady = asrOk,
            progressText = when {
                cur.downloading -> cur.progressText
                sileroOk && camOk && asrOk -> "Full AI ONNX sẵn sàng (Silero VAD + CAM++ 192D + Zipformer Vi)"
                sileroOk && camOk -> "Đã có Silero VAD + CAM++ • Chờ mạng tải Zipformer Vi (~32 MB)"
                sileroOk -> "Đã có Silero VAD • Chờ mạng tải CAM++ & Zipformer Vi"
                else -> "Đang dùng DSP nhẹ • Tự tải bộ 3 AI ONNX (~62 MB) khi có mạng"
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
            onModelsUpdated()
            return
        }
        if (!isOnline(appCtx)) return
        if (!isDownloading.compareAndSet(false, true)) return

        scope.launch(Dispatchers.IO) {
            try {
                if (!isValidFile(sileroFile(appCtx), MIN_SILERO_BYTES)) {
                    _status.value = _status.value.copy(downloading = true, progressText = "Đang tải Silero VAD (2 MB)...")
                    downloadAtomic(SILERO_URL, sileroFile(appCtx), MIN_SILERO_BYTES) { pct ->
                        _status.value = _status.value.copy(downloading = true, progressText = "Đang tải Silero VAD: $pct%")
                    }
                }
                if (!isValidFile(camPlusFile(appCtx), MIN_CAMPPLUS_BYTES)) {
                    _status.value = _status.value.copy(downloading = true, progressText = "Đang tải AI vân giọng CAM++ (28 MB)...")
                    downloadAtomic(CAMPPLUS_URL, camPlusFile(appCtx), MIN_CAMPPLUS_BYTES) { pct ->
                        _status.value = _status.value.copy(downloading = true, progressText = "Đang tải AI CAM++: $pct%")
                    }
                    // Kích hoạt nóng ngay Silero + CAM++ trước khi tải tiếp Zipformer
                    onModelsUpdated()
                }
                val asrDir = viAsrDir(appCtx)
                val asrTargets = listOf(
                    Triple(VI_ASR_TOKENS_URL, File(asrDir, "tokens.txt"), MIN_ASR_TOK_BYTES to "Từ điển Zipformer"),
                    Triple(VI_ASR_JOINER_URL, File(asrDir, "joiner.int8.onnx"), MIN_ASR_JOIN_BYTES to "Zipformer Joiner"),
                    Triple(VI_ASR_DECODER_URL, File(asrDir, "decoder.onnx"), MIN_ASR_DEC_BYTES to "Zipformer Decoder"),
                    Triple(VI_ASR_ENCODER_URL, File(asrDir, "encoder.int8.onnx"), MIN_ASR_ENC_BYTES to "Zipformer Vi 30M")
                )
                for ((url, target, meta) in asrTargets) {
                    val (minBytes, label) = meta
                    if (!isValidFile(target, minBytes)) {
                        _status.value = _status.value.copy(downloading = true, progressText = "Đang tải $label...")
                        downloadAtomic(url, target, minBytes) { pct ->
                            _status.value = _status.value.copy(downloading = true, progressText = "Đang tải $label: $pct%")
                        }
                    }
                }
            } catch (_: Throwable) {
                // Giữ im lặng, lần có mạng sau tự tải tiếp; app vẫn chạy bình thường
            } finally {
                isDownloading.set(false)
                _status.value = _status.value.copy(downloading = false)
                val finalSt = refreshStatus(appCtx)
                if (finalSt.sileroReady || finalSt.camPlusReady || finalSt.asrReady) {
                    onModelsUpdated()
                }
            }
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
                    connectTimeout = 15_000
                    readTimeout = 45_000
                    instanceFollowRedirects = false
                    setRequestProperty("User-Agent", "Fadil-HUD-DNT/3.11")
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
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        downloaded += n
                        if (totalLen > 0L) {
                            val pct = ((downloaded * 100L) / totalLen).toInt().coerceIn(0, 100)
                            if (pct != lastPct && pct % 5 == 0) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                    out.flush()
                }
            }

            if (downloaded < minBytes) {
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
