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
import com.fadil.obdhud.data.SharedHttpClient
import okhttp3.Request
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
    private const val GTCRN_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/speech-enhancement-models/gtcrn_simple.onnx"
    private const val DPDFNET8_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/speech-enhancement-models/dpdfnet8.onnx"
    private const val DPDFNET4_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/speech-enhancement-models/dpdfnet4.onnx"
    private const val CAMPPLUS_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx"

    // Bản nâng cấp Zipformer Vi 68M INT8 (70.000 giờ tiếng Việt - k2-fsa/sherpa-onnx chính thức)
    private const val VI_ASR_68M_ARCHIVE_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-zipformer-vi-int8-2025-04-20.tar.bz2"

    // Giọng AI Neural tiếng Việt 100% Offline đời mới (Supertonic 3 INT8 ~79 MB, 44.1 kHz, 4 chất giọng F1/F2/F3/M1)
    private const val VI_TTS_SUPERTONIC_ARCHIVE_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/sherpa-onnx-supertonic-3-tts-int8-2026-05-11.tar.bz2"
    private const val VI_TTS_SUPERTONIC_INDEXER_URL =
        "https://huggingface.co/Supertone/supertonic-3/resolve/main/onnx/unicode_indexer.json"
    private const val VI_TTS_SUPERTONIC_STYLE_BASE_URL =
        "https://huggingface.co/Supertone/supertonic-3/resolve/main/voice_styles/"
    private val VI_TTS_STYLE_NAMES = listOf("F1", "F2", "F3", "M1")
    private const val MIN_TTS_SUPERTONIC_ARCHIVE_BYTES = 50_000_000L
    private const val MIN_TTS_ONNX_SMALL_BYTES = 300_000L
    private const val MIN_TTS_ONNX_LARGE_BYTES = 5_000_000L
    private const val MIN_TTS_JSON_BYTES = 1_000L

    private const val MIN_SILERO_BYTES = 400_000L
    private const val MIN_GTCRN_BYTES = 350_000L
    private const val MIN_DPDFNET8_BYTES = 10_000_000L
    private const val MIN_DPDFNET4_BYTES = 7_500_000L
    private const val MIN_CAMPPLUS_BYTES = 20_000_000L
    private const val MIN_ASR_68M_ARCHIVE_BYTES = 45_000_000L
    private const val MIN_ASR_68M_ENC_BYTES = 50_000_000L
    private const val MIN_ASR_30M_ENC_BYTES = 15_000_000L
    private const val MIN_ASR_DEC_BYTES = 2_000_000L
    private const val MIN_ASR_JOIN_BYTES = 500_000L
    private const val MIN_ASR_TOK_BYTES = 5_000L

    data class ModelStatus(
        val sileroReady: Boolean = false,
        val gtcrnReady: Boolean = false,
        val dpdfNet8Ready: Boolean = false,
        val dpdfNet4Ready: Boolean = false,
        val camPlusReady: Boolean = false,
        val asrReady: Boolean = false,
        val asr68mReady: Boolean = false,
        val downloading: Boolean = false,
        val progressText: String = "",
        val lastError: String = ""
    ) {
        val voiceIdReady: Boolean get() = sileroReady && camPlusReady
        val allReady: Boolean get() = sileroReady && gtcrnReady && camPlusReady && asr68mReady
    }

    private val _status = MutableStateFlow(ModelStatus())
    val status: StateFlow<ModelStatus> = _status.asStateFlow()
    private val isDownloading = AtomicBoolean(false)
    // Scope chạy nền độc lập để không bao giờ bị hủy ngang khi người dùng đóng màn hình Cài đặt
    private val downloaderScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun modelDir(context: Context): File = File(context.filesDir, "voice_models").apply { mkdirs() }
    fun sileroFile(context: Context): File = File(modelDir(context), "silero_vad.onnx")
    fun gtcrnFile(context: Context): File = File(modelDir(context), "gtcrn_simple.onnx")
    fun dpdfNet8File(context: Context): File = File(modelDir(context), "dpdfnet8.onnx")
    fun dpdfNet4File(context: Context): File = File(modelDir(context), "dpdfnet4.onnx")
    fun camPlusFile(context: Context): File = File(modelDir(context), "campplus_sv.onnx")
    fun viAsr68mDir(context: Context): File = File(modelDir(context), "vi_asr_68m").apply { mkdirs() }
    fun viTtsDir(context: Context): File = File(modelDir(context), "vi_tts_supertonic3").apply { mkdirs() }
    private val isDownloadingTts = AtomicBoolean(false)

    /**
     * Dọn sạch gói giọng Piper VAIS-1000 cũ (~61 MB) để giải phóng bộ nhớ khi nâng cấp lên Supertonic 3.
     */
    fun cleanupLegacyPiperTts(context: Context) {
        runCatching {
            val legacyDir = File(modelDir(context), "vi_tts_piper")
            if (legacyDir.exists()) legacyDir.deleteRecursively()
            val legacyArchive = File(modelDir(context), "vits_piper_vi_medium.tar.bz2")
            if (legacyArchive.exists()) legacyArchive.delete()
        }
    }

    fun isViTtsReady(context: Context): Boolean {
        val dir = viTtsDir(context)
        return isValidFile(File(dir, "duration_predictor.int8.onnx"), MIN_TTS_ONNX_SMALL_BYTES) &&
            isValidFile(File(dir, "text_encoder.int8.onnx"), MIN_TTS_ONNX_LARGE_BYTES) &&
            isValidFile(File(dir, "vector_estimator.int8.onnx"), MIN_TTS_ONNX_LARGE_BYTES) &&
            isValidFile(File(dir, "vocoder.int8.onnx"), MIN_TTS_ONNX_LARGE_BYTES) &&
            isValidFile(File(dir, "tts.json"), MIN_TTS_JSON_BYTES) &&
            isValidFile(File(dir, "unicode_indexer.json"), MIN_TTS_JSON_BYTES) &&
            isValidFile(File(dir, "F1.json"), MIN_TTS_JSON_BYTES)
    }

    fun isViTtsDownloading(): Boolean = isDownloadingTts.get()

    /**
     * Tải riêng gói giọng AI Neural tiếng Việt 100% Offline (Supertonic 3 INT8 ~79 MB, 44.1 kHz, 4 chất giọng).
     */
    fun downloadViTtsAsync(
        context: Context,
        onProgress: (String) -> Unit,
        onDone: (Boolean, String) -> Unit
    ) {
        val appCtx = context.applicationContext
        cleanupLegacyPiperTts(appCtx)
        if (isViTtsReady(appCtx)) {
            onDone(true, "Giọng AI Offline Supertonic 3 (44.1 kHz) đã sẵn sàng!")
            return
        }
        if (!isOnline(appCtx)) {
            onDone(false, "Chưa có kết nối Wi-Fi/4G để tải giọng AI Offline.")
            return
        }
        if (!isDownloadingTts.compareAndSet(false, true)) {
            onProgress("Đang tải giọng AI Offline Supertonic 3, vui lòng chờ...")
            return
        }
        downloaderScope.launch {
            var ok = false
            var msg = ""
            try {
                val dir = viTtsDir(appCtx)
                // 1. Tải bảng Unicode indexer (~120 KB) + 4 chất giọng F1/F2/F3/M1 (~50 KB/giọng)
                val idxFile = File(dir, "unicode_indexer.json")
                if (!isValidFile(idxFile, MIN_TTS_JSON_BYTES)) {
                    onProgress("Đang tải bảng ký tự tiếng Việt (unicode_indexer)...")
                    val idxOk = downloadAtomic(VI_TTS_SUPERTONIC_INDEXER_URL, idxFile, MIN_TTS_JSON_BYTES) { pct ->
                        onProgress("Đang tải bảng ký tự tiếng Việt: $pct%")
                    }
                    if (!idxOk) {
                        msg = "Không tải được unicode_indexer.json (kiểm tra mạng)"
                    }
                }
                if (msg.isBlank()) {
                    for (styleName in VI_TTS_STYLE_NAMES) {
                        val sf = File(dir, "$styleName.json")
                        if (!isValidFile(sf, MIN_TTS_JSON_BYTES)) {
                            onProgress("Đang tải chất giọng $styleName...")
                            val sOk = downloadAtomic("$VI_TTS_SUPERTONIC_STYLE_BASE_URL$styleName.json", sf, MIN_TTS_JSON_BYTES) {}
                            if (!sOk && styleName == "F1") {
                                msg = "Không tải được chất giọng F1.json (kiểm tra mạng)"
                                break
                            }
                        }
                    }
                }
                // 2. Tải & giải nén 4 model ONNX INT8 + tts.json (~79 MB)
                val modelsReady = isValidFile(File(dir, "duration_predictor.int8.onnx"), MIN_TTS_ONNX_SMALL_BYTES) &&
                    isValidFile(File(dir, "text_encoder.int8.onnx"), MIN_TTS_ONNX_LARGE_BYTES) &&
                    isValidFile(File(dir, "vector_estimator.int8.onnx"), MIN_TTS_ONNX_LARGE_BYTES) &&
                    isValidFile(File(dir, "vocoder.int8.onnx"), MIN_TTS_ONNX_LARGE_BYTES) &&
                    isValidFile(File(dir, "tts.json"), MIN_TTS_JSON_BYTES)

                if (msg.isBlank() && !modelsReady) {
                    val archiveFile = File(modelDir(appCtx), "supertonic3_vi_int8.tar.bz2")
                    onProgress("Đang tải giọng AI Supertonic 3 (~79 MB)...")
                    val dlOk = downloadAtomic(VI_TTS_SUPERTONIC_ARCHIVE_URL, archiveFile, MIN_TTS_SUPERTONIC_ARCHIVE_BYTES) { pct ->
                        onProgress("Đang tải giọng AI Supertonic 3: $pct%")
                    }
                    if (dlOk) {
                        onProgress("Đang giải nén giọng AI Supertonic 3...")
                        val extOk = extractSupertonicViTtsArchive(archiveFile, dir)
                        runCatching { archiveFile.delete() }
                        if (!extOk) {
                            msg = "Giải nén gói Supertonic 3 thất bại (kiểm tra dung lượng trống >200 MB)"
                        }
                    } else {
                        runCatching { archiveFile.delete() }
                        msg = "Tải giọng AI Supertonic 3 bị gián đoạn — thử lại khi mạng ổn định"
                    }
                }
                ok = isViTtsReady(appCtx)
                if (ok) {
                    msg = "✅ Đã tải xong giọng AI Supertonic 3 (44.1 kHz, 100% không cần 4G)!"
                } else if (msg.isBlank()) {
                    msg = "Gói giọng AI Supertonic 3 chưa đầy đủ, vui lòng thử tải lại."
                }
            } catch (t: Throwable) {
                msg = "Lỗi tải giọng AI Supertonic 3: ${t.message ?: t.javaClass.simpleName}"
            } finally {
                isDownloadingTts.set(false)
                onDone(ok, msg)
            }
        }
    }

    private fun extractSupertonicViTtsArchive(archiveFile: File, targetDir: File): Boolean {
        if (!archiveFile.exists()) return false
        targetDir.mkdirs()
        val wantedFiles = setOf(
            "duration_predictor.int8.onnx",
            "text_encoder.int8.onnx",
            "vector_estimator.int8.onnx",
            "vocoder.int8.onnx",
            "tts.json"
        )
        return runCatching {
            val buf = ByteArray(32 * 1024)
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
                    if (baseName !in wantedFiles) continue
                    val target = File(targetDir, baseName)
                    val part = File(targetDir, "$baseName.part")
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
        val gtcrnOk = isValidFile(gtcrnFile(context), MIN_GTCRN_BYTES)
        val dpdf8Ok = isValidFile(dpdfNet8File(context), MIN_DPDFNET8_BYTES)
        val dpdf4Ok = isValidFile(dpdfNet4File(context), MIN_DPDFNET4_BYTES)
        val dpdfOk = dpdf8Ok || dpdf4Ok
        val camOk = isValidFile(camPlusFile(context), MIN_CAMPPLUS_BYTES)
        val asr68Ok = isViAsr68mReady(context)
        val asr30Ok = !asr68Ok && isViAsrLegacy30mReady(context)
        val asrAnyOk = asr68Ok || asr30Ok
        val cur = _status.value
        val allOk = sileroOk && gtcrnOk && camOk && asr68Ok
        val updated = cur.copy(
            sileroReady = sileroOk,
            gtcrnReady = gtcrnOk,
            dpdfNet8Ready = dpdf8Ok,
            dpdfNet4Ready = dpdf4Ok,
            camPlusReady = camOk,
            asrReady = asrAnyOk,
            asr68mReady = asr68Ok,
            lastError = if (allOk) "" else cur.lastError,
            progressText = when {
                cur.downloading -> cur.progressText
                allOk -> if (dpdf8Ok) "Đang dùng bộ AI đầy đủ (Zipformer 68M + GTCRN + DPDFNet8 + Silero VAD + CAM++)" else "Đang dùng bộ 4 AI siêu nhanh (Zipformer 68M + GTCRN + Silero VAD + CAM++)"
                sileroOk && gtcrnOk && dpdfOk && camOk && asr68Ok -> "Đang dùng DPDFNet4 • Chờ mạng nâng cấp DPDFNet8 (13.9 MB)"
                sileroOk && camOk && asr30Ok -> "Đang dùng Zipformer 30M • Chờ mạng nâng cấp bản 68M (~60 MB)"
                asr68Ok && sileroOk && camOk && !gtcrnOk -> "Đã có Zipformer 68M + VAD + CAM++ • Chờ tải AI khử ồn GTCRN (0.5 MB)"
                asr68Ok -> "Đã lên Zipformer Vi 68M • Chờ tải bổ sung GTCRN / Silero VAD / CAM++"
                sileroOk && camOk -> "Đã có Silero VAD + CAM++ • Chờ mạng tải Zipformer Vi 68M (~60 MB)"
                sileroOk -> "Đã có Silero VAD • Chờ mạng tải GTCRN, CAM++ & Zipformer Vi 68M"
                else -> "Đang dùng DSP nhẹ • Tự tải bộ 4 AI ONNX bản 68M (~91 MB) khi có mạng"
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
                    _status.value = _status.value.copy(downloading = true, progressText = "Đang tải Silero VAD (0.6 MB)...")
                    val ok = downloadAtomic(SILERO_URL, sileroFile(appCtx), MIN_SILERO_BYTES) { pct ->
                        _status.value = _status.value.copy(downloading = true, progressText = "Đang tải Silero VAD: $pct%")
                    }
                    if (!ok) errMsg = "Không tải được Silero VAD (mạng yếu hoặc đứt kết nối)"
                }
                if (!isValidFile(gtcrnFile(appCtx), MIN_GTCRN_BYTES)) {
                    _status.value = _status.value.copy(downloading = true, progressText = "Đang tải AI khử ồn khoang lái GTCRN (0.5 MB)...")
                    val ok = downloadAtomic(GTCRN_URL, gtcrnFile(appCtx), MIN_GTCRN_BYTES) { pct ->
                        _status.value = _status.value.copy(downloading = true, progressText = "Đang tải AI khử ồn GTCRN: $pct%")
                    }
                    if (!ok && errMsg.isBlank()) errMsg = "Không tải được AI khử ồn GTCRN (mạng yếu hoặc đứt kết nối)"
                    if (ok) onModelsUpdated()
                }
                if (com.fadil.obdhud.data.PrefsManager(appCtx).dpdfNetHeavyEnhancerEnabled && !isValidFile(dpdfNet8File(appCtx), MIN_DPDFNET8_BYTES)) {
                    _status.value = _status.value.copy(downloading = true, progressText = "Đang tải AI lọc ồn tối đa DPDFNet8 (13.9 MB)...")
                    val ok8 = downloadAtomic(DPDFNET8_URL, dpdfNet8File(appCtx), MIN_DPDFNET8_BYTES) { pct ->
                        _status.value = _status.value.copy(downloading = true, progressText = "Đang tải AI lọc ồn DPDFNet8: $pct%")
                    }
                    if (ok8) {
                        onModelsUpdated()
                    } else if (!isValidFile(dpdfNet4File(appCtx), MIN_DPDFNET4_BYTES)) {
                        _status.value = _status.value.copy(downloading = true, progressText = "Dự phòng tải DPDFNet4 (11 MB)...")
                        val ok4 = downloadAtomic(DPDFNET4_URL, dpdfNet4File(appCtx), MIN_DPDFNET4_BYTES) { pct ->
                            _status.value = _status.value.copy(downloading = true, progressText = "Đang tải AI lọc ồn DPDFNet4: $pct%")
                        }
                        if (!ok4 && errMsg.isBlank()) errMsg = "Không tải được DPDFNet8/4 (mạng yếu hoặc đứt kết nối)"
                        if (ok4) onModelsUpdated()
                    }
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
                if (finalSt.sileroReady || finalSt.gtcrnReady || finalSt.camPlusReady || finalSt.asrReady) {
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
        return try {
            val request = Request.Builder()
                .url(urlStr)
                .header("User-Agent", "Fadil-HUD-DNT/3.55")
                .get()
                .build()
            SharedHttpClient.downloadClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return false
                val body = resp.body ?: return false
                val totalLen = body.contentLength()
                var downloaded = 0L
                var lastPct = -1
                body.byteStream().use { input ->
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
                part.renameTo(target)
            }
        } catch (_: Throwable) {
            runCatching { part.delete() }
            false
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
