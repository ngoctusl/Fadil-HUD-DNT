package com.fadil.obdhud.updater

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import com.fadil.obdhud.BuildConfig
import com.fadil.obdhud.R
import com.fadil.obdhud.data.PrefsManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile

enum class UpdatePhase {
    IDLE,
    CHECKING,
    UP_TO_DATE,
    AVAILABLE,
    DOWNLOADING,
    READY_TO_INSTALL,
    ERROR
}

data class ReleaseInfo(
    val versionName: String,
    val tagName: String,
    val changelogClean: String,
    val apkDownloadUrl: String,
    val apkFileName: String,
    val expectedSize: Long,
    val expectedSha256: String?,
    val sha256Url: String?
)

/**
 * Trạng thái tải cập nhật dùng chung toàn app (Foreground UI + Background JobService).
 */
data class AppUpdateDownloadState(
    val phase: UpdatePhase = UpdatePhase.IDLE,
    val release: ReleaseInfo? = null,
    val progressPercent: Int = 0,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val apkFilePath: String? = null,
    val statusMessage: String = ""
)

/**
 * Hệ thống Tự cập nhật 4 lớp (In-App Self-Updater) chuẩn cho Fadil-HUD-DNT:
 * 1. GitHub Releases API + ETag / If-None-Match + JSON cache + dự phòng 403/Rate-Limit (GET redirect + HEAD Content-Length).
 * 2. Tải nguyên tử vào filesDir/updates (.apk.part -> .apk) + Range Resume + xử lý HTTP 416 + 3x retry backoff 1.5s-3s.
 * 3. Fail-Fast In-Stream Verification:
 *    - Header (0%): chặn Content-Type text/plain or text/html hoặc application/json, chặn lệch kích thước existing + Content-Length != expectedSize.
 *    - Chunk đầu (<1s): kiểm tra magic 4 byte ZIP/APK PK\x03\x04 (0x50 0x4B 0x03 0x04), chặn HTML/XML/JSON.
 *    - Streaming SHA-256 song song trên RAM + ngắt ngay nếu vượt expectedSize.
 *    - verifyApkIntegrity cuối cùng (và kiểm lại cả APK lưu sẵn): khớp size, khớp SHA-256, ZipFile có AndroidManifest.xml, PackageManager.getPackageArchiveInfo != null.
 *    - Luôn xóa sạch .part/.apk hỏng trước khi retry (không nối đè lên file lỗi).
 * 4. Đồng bộ StateFlow dùng chung + tránh xung đột Background/Foreground + thông báo tiến trình im lặng & thông báo cài đặt 1 chạm qua FileProvider.
 */
object AppUpdater {
    private val REGEX_SHA256_EXACT = Regex("^[a-fA-F0-9]{64}$")
    private val REGEX_SHA256_FIND = Regex("([a-fA-F0-9]{64})")

    private const val GITHUB_REPO = "ngoctusl/Fadil-HUD-DNT"
    private const val API_LATEST_URL = "https://api.github.com/repos/$GITHUB_REPO/releases/latest"
    private const val WEB_LATEST_URL = "https://github.com/$GITHUB_REPO/releases/latest"

    private const val CHANNEL_PROGRESS = "fadil_hud_update_progress"
    private const val CHANNEL_READY = "fadil_hud_update_ready"
    private const val NOTIF_PROGRESS_ID = 2001
    private const val NOTIF_READY_ID = 2002
    private const val JOB_ID_UPDATE_CHECK = 3001
    private const val CHECK_INTERVAL_MS = 4 * 60 * 60 * 1000L // 4 giờ
    private const val MIN_APK_BYTES_WITHOUT_EXPECTED = 5L * 1024L * 1024L // 5 MB fallback floor

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val opMutex = Mutex()
    private val isBusy = AtomicBoolean(false)

    private val _state = MutableStateFlow(AppUpdateDownloadState())
    val state: StateFlow<AppUpdateDownloadState> = _state.asStateFlow()

    fun isActivelyWorking(): Boolean = isBusy.get()

    fun schedulePeriodicBackgroundCheck(context: Context) {
        val appCtx = context.applicationContext
        val scheduler = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
        val component = ComponentName(appCtx, UpdateCheckJobService::class.java)
        val jobInfo = JobInfo.Builder(JOB_ID_UPDATE_CHECK, component)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPeriodic(CHECK_INTERVAL_MS)
            .setPersisted(true)
            .build()
        runCatching { scheduler.schedule(jobInfo) }
    }

    fun checkInBackgroundIfDue(context: Context, forceIgnoreInterval: Boolean = false) {
        val appCtx = context.applicationContext
        // Tránh xung đột nếu Foreground đang kiểm tra hoặc đang ghi .part
        if (isBusy.get()) return
        val prefs = PrefsManager(appCtx)
        if (!isNetworkAvailable(appCtx)) return
        val now = System.currentTimeMillis()
        if (!forceIgnoreInterval && now - prefs.lastUpdateCheckMs < CHECK_INTERVAL_MS) return
        checkForUpdates(appCtx, manual = false)
    }

    fun checkForUpdates(context: Context, manual: Boolean) {
        val appCtx = context.applicationContext
        if (!manual && isBusy.get()) return

        scope.launch {
            opMutex.withLock {
                isBusy.set(true)
                try {
                    if (!isNetworkAvailable(appCtx)) {
                        if (manual) {
                            _state.value = AppUpdateDownloadState(
                                phase = UpdatePhase.ERROR,
                                statusMessage = "Không có kết nối mạng để kiểm tra phiên bản mới."
                            )
                        }
                        return@withLock
                    }

                    val prefs = PrefsManager(appCtx)
                    if (manual) {
                        _state.value = _state.value.copy(
                            phase = UpdatePhase.CHECKING,
                            statusMessage = "Đang kiểm tra phiên bản mới..."
                        )
                    }

                    val release = fetchLatestRelease(prefs)
                    prefs.lastUpdateCheckMs = System.currentTimeMillis()

                    if (release == null) {
                        if (manual) {
                            _state.value = AppUpdateDownloadState(
                                phase = UpdatePhase.ERROR,
                                statusMessage = "Không thể kiểm tra bản cập nhật lúc này. Vui lòng thử lại sau."
                            )
                        }
                        return@withLock
                    }

                    if (!isNewerVersion(release.versionName, BuildConfig.VERSION_NAME)) {
                        if (manual) {
                            _state.value = AppUpdateDownloadState(
                                phase = UpdatePhase.UP_TO_DATE,
                                release = release,
                                statusMessage = "Bạn đang ở phiên bản mới nhất (v${BuildConfig.VERSION_NAME})."
                            )
                        }
                        return@withLock
                    }

                    val resolvedSha = release.expectedSha256
                        ?: release.sha256Url?.let { fetchExpectedSha256(it) }
                    val verifiedRelease = release.copy(expectedSha256 = resolvedSha)

                    // Kiểm tra lại toàn vẹn APK đã lưu sẵn trên máy trước khi báo sẵn sàng cài
                    val existingApk = getFinalApkFile(appCtx, verifiedRelease)
                    if (existingApk.exists()) {
                        if (verifyApkIntegrity(appCtx, existingApk, verifiedRelease.expectedSize, verifiedRelease.expectedSha256)) {
                            _state.value = AppUpdateDownloadState(
                                phase = UpdatePhase.READY_TO_INSTALL,
                                release = verifiedRelease,
                                progressPercent = 100,
                                downloadedBytes = existingApk.length(),
                                totalBytes = existingApk.length(),
                                apkFilePath = existingApk.absolutePath,
                                statusMessage = "Đã tải xong bản cập nhật v${verifiedRelease.versionName}."
                            )
                            showInstallReadyNotification(appCtx, verifiedRelease, existingApk)
                            return@withLock
                        } else {
                            // File lưu sẵn bị hỏng -> xóa sạch trước khi tải lại
                            runCatching { existingApk.delete() }
                        }
                    }

                    _state.value = AppUpdateDownloadState(
                        phase = UpdatePhase.AVAILABLE,
                        release = verifiedRelease,
                        statusMessage = "Có phiên bản mới v${verifiedRelease.versionName}."
                    )

                    if (prefs.autoDownloadUpdate) {
                        downloadWithRetriesLocked(appCtx, verifiedRelease)
                    }
                } finally {
                    isBusy.set(false)
                }
            }
        }
    }

    fun startDownloadNow(context: Context) {
        val release = _state.value.release ?: return
        val appCtx = context.applicationContext
        scope.launch {
            opMutex.withLock {
                isBusy.set(true)
                try {
                    downloadWithRetriesLocked(appCtx, release)
                } finally {
                    isBusy.set(false)
                }
            }
        }
    }

    /**
     * Tìm file APK bản cập nhật mới hơn phiên bản hiện tại đã tải sẵn trên máy (kể cả khi vừa khởi động lại app).
     */
    fun findNewestReadyApk(context: Context): Pair<File, String>? {
        val st = _state.value
        if (st.phase == UpdatePhase.READY_TO_INSTALL && !st.apkFilePath.isNullOrBlank()) {
            val f = File(st.apkFilePath)
            if (f.exists() && f.length() > 1_000_000L) {
                return f to (st.release?.versionName?.ifBlank { "mới" } ?: "mới")
            }
        }
        val appCtx = context.applicationContext
        val dir = File(appCtx.filesDir, "updates")
        if (!dir.exists() || !dir.isDirectory) return null
        val curVer = BuildConfig.VERSION_NAME
        val candidates = dir.listFiles { f ->
            f.isFile && f.name.endsWith(".apk", ignoreCase = true) && !f.name.endsWith(".part", ignoreCase = true) && f.length() > 1_000_000L
        }?.sortedByDescending { it.lastModified() }.orEmpty()
        for (apk in candidates) {
            val info = runCatching {
                appCtx.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
            }.getOrNull() ?: continue
            val pkg = info.packageName.orEmpty()
            val verName = info.versionName.orEmpty()
            if (pkg == appCtx.packageName && verName.isNotBlank() && isNewerVersion(verName, curVer)) {
                return apk to verName
            }
        }
        return null
    }

    fun launchInstaller(context: Context, apkFile: File): Boolean {
        if (!apkFile.exists()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(permIntent) }
            return false
        }

        return runCatching {
            val apkUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(installIntent)
            true
        }.getOrDefault(false)
    }

    /**
     * Lọc bỏ URL thô và boilerplate kỹ thuật khỏi changelog trước khi hiển thị UI.
     */
    fun sanitizeChangelog(raw: String): String {
        val lines = raw.lines()
            .map { it.trim() }
            .filter { line ->
                line.isNotBlank() &&
                    !line.contains("http://", ignoreCase = true) &&
                    !line.contains("https://", ignoreCase = true) &&
                    !line.startsWith("Full Changelog", ignoreCase = true) &&
                    !line.startsWith("**Full Changelog", ignoreCase = true)
            }
        return if (lines.isEmpty()) "Cải thiện độ ổn định và hiệu năng vận hành." else lines.joinToString("\n")
    }

    private fun fetchLatestRelease(prefs: PrefsManager): ReleaseInfo? {
        val apiResult = runCatching {
            val conn = (URL(API_LATEST_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10000
                readTimeout = 12000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "Fadil-HUD-DNT/${BuildConfig.VERSION_NAME}")
                val etag = prefs.updateEtag
                if (etag.isNotBlank()) {
                    setRequestProperty("If-None-Match", etag)
                }
            }

            try {
                when (conn.responseCode) {
                    HttpURLConnection.HTTP_OK -> {
                        val body = conn.inputStream.bufferedReader().use { it.readText() }
                        conn.getHeaderField("ETag")?.let { prefs.updateEtag = it }
                        prefs.updateCachedJson = body
                        parseReleaseJson(body)
                    }
                    HttpURLConnection.HTTP_NOT_MODIFIED -> {
                        val cached = prefs.updateCachedJson
                        if (cached.isNotBlank()) parseReleaseJson(cached) else null
                    }
                    HttpURLConnection.HTTP_FORBIDDEN, 429 -> {
                        fetchReleaseViaRedirectFallback()
                    }
                    else -> null
                }
            } finally {
                runCatching { conn.disconnect() }
            }
        }.getOrNull()

        return apiResult ?: runCatching { fetchReleaseViaRedirectFallback() }.getOrNull()
    }

    /**
     * Dự phòng khi gặp 403 / Rate Limit:
     * GET /releases/latest (followRedirects=false) -> Location /releases/tag/vX.Y.Z -> HEAD lấy Content-Length.
     */
    private fun fetchReleaseViaRedirectFallback(): ReleaseInfo? {
        val conn = (URL(WEB_LATEST_URL).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            requestMethod = "GET"
            connectTimeout = 10000
            readTimeout = 10000
            setRequestProperty("User-Agent", "Fadil-HUD-DNT/${BuildConfig.VERSION_NAME}")
        }
        val location = try {
            conn.getHeaderField("Location")
        } finally {
            runCatching { conn.disconnect() }
        } ?: return null
        val tag = location.substringAfterLast("/releases/tag/", "").substringBefore("?").trim()
        if (tag.isBlank()) return null

        val ver = extractVersionNumber(tag)
        val apkName = "Fadil-HUD-DNT-v$ver.apk"
        val dlUrl = "https://github.com/$GITHUB_REPO/releases/download/$tag/$apkName"
        val shaUrl = "$dlUrl.sha256"

        val headSize = runCatching {
            val headConn = (URL(dlUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                instanceFollowRedirects = true
                connectTimeout = 10000
                readTimeout = 10000
                setRequestProperty("User-Agent", "Fadil-HUD-DNT/${BuildConfig.VERSION_NAME}")
            }
            try {
                if (headConn.responseCode in 200..299) headConn.contentLengthLong else -1L
            } finally {
                runCatching { headConn.disconnect() }
            }
        }.getOrDefault(-1L)

        return ReleaseInfo(
            versionName = ver,
            tagName = tag,
            changelogClean = "Bản cập nhật mới v$ver.",
            apkDownloadUrl = dlUrl,
            apkFileName = apkName,
            expectedSize = headSize,
            expectedSha256 = null,
            sha256Url = shaUrl
        )
    }

    @Serializable
    private data class GitHubAssetDto(
        val name: String = "",
        @SerialName("browser_download_url") val browserDownloadUrl: String = "",
        val size: Long = -1L,
        val digest: String? = null
    )

    @Serializable
    private data class GitHubReleaseDto(
        @SerialName("tag_name") val tagName: String = "",
        val body: String? = null,
        val assets: List<GitHubAssetDto> = emptyList()
    )

    private val releaseJsonParser = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private fun parseReleaseJson(jsonText: String): ReleaseInfo? {
        val dto = runCatching {
            releaseJsonParser.decodeFromString(GitHubReleaseDto.serializer(), jsonText)
        }.getOrNull() ?: return null
        val tag = dto.tagName.trim()
        if (tag.isBlank() || dto.assets.isEmpty()) return null
        val ver = extractVersionNumber(tag)
        val cleanNotes = sanitizeChangelog(dto.body.orEmpty())

        data class ApkCandidate(val name: String, val url: String, val size: Long, val digest: String?, val priority: Int)
        val candidates = mutableListOf<ApkCandidate>()
        var shaUrl: String? = null

        for (a in dto.assets) {
            val name = a.name
            val url = a.browserDownloadUrl
            val size = a.size
            val rawDigest = a.digest.orEmpty().trim()
            val parsedDigest = if (rawDigest.startsWith("sha256:", ignoreCase = true)) {
                rawDigest.substringAfter(":").trim().takeIf { it.matches(REGEX_SHA256_EXACT) }
            } else null

            if (name.endsWith(".apk", ignoreCase = true)) {
                val lower = name.lowercase()
                val prio = when {
                    lower.contains("arm64") -> 3
                    lower.contains("universal") -> 2
                    else -> 1
                }
                candidates.add(ApkCandidate(name, url, size, parsedDigest, prio))
            } else if (name.endsWith(".sha256", ignoreCase = true)) {
                shaUrl = url
            }
        }

        val best = candidates.maxByOrNull { it.priority } ?: return null
        return ReleaseInfo(
            versionName = ver,
            tagName = tag,
            changelogClean = cleanNotes,
            apkDownloadUrl = best.url,
            apkFileName = best.name,
            expectedSize = best.size,
            expectedSha256 = best.digest,
            sha256Url = shaUrl
        )
    }

    private suspend fun downloadWithRetriesLocked(context: Context, release: ReleaseInfo) {
        val updatesDir = File(context.filesDir, "updates").apply { mkdirs() }
        val finalApk = getFinalApkFile(context, release)
        val partFile = File(updatesDir, "${release.apkFileName}.part")

        val expectedSha = release.expectedSha256 ?: release.sha256Url?.let { fetchExpectedSha256(it) }
        val backoffDelays = longArrayOf(1500L, 2500L, 3000L)

        for (attempt in 1..3) {
            try {
                _state.value = AppUpdateDownloadState(
                    phase = UpdatePhase.DOWNLOADING,
                    release = release,
                    progressPercent = 0,
                    statusMessage = "Đang tải bản cập nhật v${release.versionName}..."
                )
                downloadSingleAttempt(context, release, partFile, finalApk, expectedSha)
                cancelProgressNotification(context)

                // Tự dọn các file APK bản cũ trong thư mục updates
                updatesDir.listFiles()?.forEach { f ->
                    if (f.name != finalApk.name) runCatching { f.delete() }
                }

                _state.value = AppUpdateDownloadState(
                    phase = UpdatePhase.READY_TO_INSTALL,
                    release = release,
                    progressPercent = 100,
                    downloadedBytes = finalApk.length(),
                    totalBytes = finalApk.length(),
                    apkFilePath = finalApk.absolutePath,
                    statusMessage = "Đã tải xong bản cập nhật v${release.versionName}."
                )
                showInstallReadyNotification(context, release, finalApk)
                return
            } catch (e: Exception) {
                // Quy tắc bắt buộc: LUÔN xóa sạch file .part / .apk hỏng trước khi retry
                runCatching { partFile.delete() }
                runCatching { finalApk.delete() }
                if (attempt < 3) {
                    delay(backoffDelays[attempt - 1])
                } else {
                    cancelProgressNotification(context)
                    _state.value = AppUpdateDownloadState(
                        phase = UpdatePhase.ERROR,
                        release = release,
                        statusMessage = "Tải cập nhật thất bại sau 3 lần thử. Vui lòng thử lại khi sóng ổn định."
                    )
                }
            }
        }
    }

    private fun downloadSingleAttempt(
        context: Context,
        release: ReleaseInfo,
        partFile: File,
        finalApk: File,
        expectedSha256: String?
    ) {
        var existingBytes = if (partFile.exists()) partFile.length() else 0L
        if (release.expectedSize > 0L && existingBytes >= release.expectedSize) {
            // .part đã đầy hoặc vượt -> xóa để tránh 416 / file hỏng
            runCatching { partFile.delete() }
            existingBytes = 0L
        }

        var conn = openDownloadConnection(release.apkDownloadUrl, existingBytes)
        var code = conn.responseCode

        // Xử lý HTTP 416 Range Not Satisfiable -> xóa .part tải lại từ đầu
        if (code == 416) {
            conn.disconnect()
            runCatching { partFile.delete() }
            existingBytes = 0L
            conn = openDownloadConnection(release.apkDownloadUrl, 0L)
            code = conn.responseCode
        }

        val appendMode = (code == HttpURLConnection.HTTP_PARTIAL && existingBytes > 0L)
        if (code != HttpURLConnection.HTTP_OK && !appendMode) {
            conn.disconnect()
            throw IOException("HTTP $code")
        }
        if (!appendMode && existingBytes > 0L) {
            runCatching { partFile.delete() }
            existingBytes = 0L
        }

        // Fail-Fast #1 (Header 0%): Chặn Content-Type text/plain or text/html hoặc application/json (captive portal/error page)
        val contentType = (conn.contentType ?: "").lowercase()
        if (contentType.startsWith("text/") || contentType.contains("application/json")) {
            conn.disconnect()
            throw IOException("Phản hồi không phải tệp nhị phân ($contentType)")
        }

        val contentLen = conn.contentLengthLong
        val totalBytes = if (contentLen > 0L) existingBytes + contentLen else release.expectedSize

        // Fail-Fast #2 (Header 0%): Kiểm tra existing + Content-Length == expectedSize
        if (release.expectedSize > 0L && contentLen > 0L && (existingBytes + contentLen) != release.expectedSize) {
            conn.disconnect()
            throw IOException("Kích thước tải về không khớp (${existingBytes + contentLen} != ${release.expectedSize})")
        }

        // Chuẩn bị Streaming SHA-256 trên RAM (nạp trước phần .part cũ nếu đang Range resume)
        val shaDigest = MessageDigest.getInstance("SHA-256")
        if (appendMode && partFile.exists()) {
            partFile.inputStream().use { prevIn ->
                val headBuf = ByteArray(4)
                val headRead = prevIn.read(headBuf)
                if (!isValidApkMagic(headBuf, headRead)) {
                    conn.disconnect()
                    throw IOException("Phần tải trước đó không hợp lệ")
                }
                shaDigest.update(headBuf, 0, headRead)
                val prevBuf = ByteArray(16 * 1024)
                while (true) {
                    val n = prevIn.read(prevBuf)
                    if (n <= 0) break
                    shaDigest.update(prevBuf, 0, n)
                }
            }
        }

        val buffer = ByteArray(16 * 1024)
        var downloaded = existingBytes
        var lastNotifMs = 0L

        try {
            conn.inputStream.use { input ->
                FileOutputStream(partFile, appendMode).use { output ->
                var needMagicCheck = !appendMode
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break

                    // Fail-Fast #3 (Chunk đầu < 1s): Chữ ký ZIP/APK 4 byte PK\x03\x04 + chặn HTML/XML/JSON
                    if (needMagicCheck) {
                        if (!isValidApkMagic(buffer, read) || looksLikeTextPayload(buffer, read)) {
                            throw IOException("Gói dữ liệu đầu tiên không phải tệp APK hợp lệ")
                        }
                        needMagicCheck = false
                    }

                    downloaded += read
                    // Fail-Fast #4 (Trong luồng): Ngắt ngay nếu vượt expectedSize
                    if (release.expectedSize > 0L && downloaded > release.expectedSize) {
                        throw IOException("Dung lượng nhận được vượt quá kích thước dự kiến")
                    }

                    shaDigest.update(buffer, 0, read)
                    output.write(buffer, 0, read)

                    val pct = if (totalBytes > 0L) ((downloaded * 100) / totalBytes).toInt().coerceIn(0, 100) else 0
                    val now = System.currentTimeMillis()
                    if (now - lastNotifMs >= 500L || pct == 100) {
                        lastNotifMs = now
                        _state.value = AppUpdateDownloadState(
                            phase = UpdatePhase.DOWNLOADING,
                            release = release,
                            progressPercent = pct,
                            downloadedBytes = downloaded,
                            totalBytes = totalBytes,
                            statusMessage = "Đang tải v${release.versionName}: $pct%"
                        )
                        showSilentProgressNotification(context, release, pct)
                    }
                }
                    output.fd.sync()
                }
            }
        } finally {
            runCatching { conn.disconnect() }
        }

        // Kiểm định streaming SHA-256 trước khi kiểm tra cấu trúc APK
        if (!expectedSha256.isNullOrBlank()) {
            val actualSha = shaDigest.digest().joinToString("") { "%02x".format(it) }
            if (!actualSha.equals(expectedSha256, ignoreCase = true)) {
                throw IOException("Mã kiểm tra SHA-256 không khớp")
            }
        }

        // Kiểm tra toàn vẹn cuối cùng (native verifyApkIntegrity) trước khi đổi tên .part -> .apk
        if (!verifyApkIntegrity(context, partFile, release.expectedSize, expectedSha256, skipShaRecalc = !expectedSha256.isNullOrBlank())) {
            throw IOException("Gói APK không vượt qua kiểm định toàn vẹn")
        }

        if (finalApk.exists()) finalApk.delete()
        if (!partFile.renameTo(finalApk)) {
            partFile.copyTo(finalApk, overwrite = true)
            partFile.delete()
        }
    }

    private fun openDownloadConnection(url: String, rangeStart: Long): HttpURLConnection {
        return (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15000
            readTimeout = 25000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Fadil-HUD-DNT/${BuildConfig.VERSION_NAME}")
            if (rangeStart > 0L) {
                setRequestProperty("Range", "bytes=$rangeStart-")
            }
        }
    }

    private fun isValidApkMagic(buf: ByteArray, len: Int): Boolean {
        return len >= 4 &&
            buf[0] == 0x50.toByte() &&
            buf[1] == 0x4B.toByte() &&
            buf[2] == 0x03.toByte() &&
            buf[3] == 0x04.toByte()
    }

    private fun looksLikeTextPayload(buf: ByteArray, len: Int): Boolean {
        val prefix = String(buf, 0, minOf(len, 16), Charsets.UTF_8).trimStart().lowercase()
        return prefix.startsWith("<!doc") ||
            prefix.startsWith("<html") ||
            prefix.startsWith("<?xml") ||
            prefix.startsWith("{\"")
    }

    /**
     * Kiểm tra toàn vẹn cuối cùng native Android:
     * - Khớp dung lượng tuyệt đối (expectedSize) hoặc >= 5 MB khi không có expectedSize.
     * - Khớp SHA-256 (nếu có digest từ GitHub Release).
     * - Mở được cấu trúc ZipFile có AndroidManifest.xml.
     * - packageManager.getPackageArchiveInfo(path, 0) != null và đúng packageName.
     */
    fun verifyApkIntegrity(
        context: Context,
        apkFile: File,
        expectedSize: Long,
        expectedSha256: String?,
        skipShaRecalc: Boolean = false
    ): Boolean {
        if (!apkFile.exists()) return false
        val len = apkFile.length()
        if (expectedSize > 0L) {
            if (len != expectedSize) return false
        } else {
            if (len < MIN_APK_BYTES_WITHOUT_EXPECTED) return false
        }

        if (!skipShaRecalc && !expectedSha256.isNullOrBlank()) {
            val actualSha = computeFileSha256(apkFile)
            if (!actualSha.equals(expectedSha256, ignoreCase = true)) return false
        }

        val zipOk = runCatching {
            ZipFile(apkFile).use { zip ->
                zip.getEntry("AndroidManifest.xml") != null
            }
        }.getOrDefault(false)
        if (!zipOk) return false

        val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageArchiveInfo(
                apkFile.absolutePath,
                PackageManager.PackageInfoFlags.of(0)
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageArchiveInfo(apkFile.absolutePath, 0)
        } ?: return false

        return pkgInfo.packageName == context.packageName
    }

    private fun fetchExpectedSha256(shaUrl: String): String? = runCatching {
        val conn = (URL(shaUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 8000
            setRequestProperty("User-Agent", "Fadil-HUD-DNT/${BuildConfig.VERSION_NAME}")
        }
        try {
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return@runCatching null
            val text = conn.inputStream.bufferedReader().use { it.readText() }.trim()
            REGEX_SHA256_FIND.find(text)?.groupValues?.get(1)
        } finally {
            runCatching { conn.disconnect() }
        }
    }.getOrNull()

    private fun computeFileSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { inp ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = inp.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun getFinalApkFile(context: Context, release: ReleaseInfo): File {
        val dir = File(context.filesDir, "updates").apply { mkdirs() }
        return File(dir, release.apkFileName.ifBlank { "Fadil-HUD-DNT-v${release.versionName}.apk" })
    }

    private fun extractVersionNumber(tag: String): String {
        val clean = tag.removePrefix("v").removePrefix("V")
        return clean.substringBefore("-").trim().ifBlank { "0.0.0" }
    }

    private fun isNewerVersion(remote: String, local: String): Boolean {
        val rParts = remote.split(".").map { it.toIntOrNull() ?: 0 }
        val lParts = local.split(".").map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(rParts.size, lParts.size)
        for (i in 0 until maxLen) {
            val r = rParts.getOrElse(i) { 0 }
            val l = lParts.getOrElse(i) { 0 }
            if (r > l) return true
            if (r < l) return false
        }
        return false
    }

    private fun isNetworkAvailable(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun ensureChannels(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_PROGRESS, "Tải cập nhật ngầm", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_READY, "Bản cập nhật sẵn sàng", NotificationManager.IMPORTANCE_DEFAULT)
        )
    }

    private fun showSilentProgressNotification(context: Context, release: ReleaseInfo, pct: Int) {
        ensureChannels(context)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notif = NotificationCompat.Builder(context, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_obd_notification)
            .setContentTitle("Đang tải bản cập nhật v${release.versionName}")
            .setContentText("Tiến độ: $pct%")
            .setProgress(100, pct, pct == 0)
            .setOngoing(true)
            .setSilent(true)
            .build()
        runCatching { nm.notify(NOTIF_PROGRESS_ID, notif) }
    }

    private fun cancelProgressNotification(context: Context) {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(NOTIF_PROGRESS_ID)
        }
    }

    private fun showInstallReadyNotification(context: Context, release: ReleaseInfo, apkFile: File) {
        runCatching {
            ensureChannels(context)
            val apkUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val pi = PendingIntent.getActivity(
                context,
                2002,
                installIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val notif = NotificationCompat.Builder(context, CHANNEL_READY)
                .setSmallIcon(R.drawable.ic_obd_notification)
                .setContentTitle("Đã tải xong bản cập nhật v${release.versionName}")
                .setContentText("Chạm để cài đặt ngay")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIF_READY_ID, notif)
        }
    }
}
