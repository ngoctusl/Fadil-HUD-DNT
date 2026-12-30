package com.fadil.obdhud.assistant

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaDataSource
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.KeyEvent
import com.fadil.obdhud.alert.TtsAlertEngine
import com.fadil.obdhud.data.SharedHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Trình phát nhạc chạy ngầm 100% ngay trong Fadil-HUD-DNT (KHÔNG mở UI Zing MP3 / YouTube):
 * - Cách 1 (V35583_ORIGINAL): GIỮ NGUYÊN 100% BẢN GỐC v3.55.83 (Zing-128 + VR/IOS/ANDROID, Range 0-1023, đệm 256KB).
 * - Cách 2 (V35583_RESILIENT_RANGE): Từ Cách 1 giữ nguyên nguồn .83 -> nâng đệm 512KB + thử lại 5 lần + giữ AudioFocus.
 * - Cách 3 (V35583_CONTINUOUS): Từ Cách 1 giữ nguyên nguồn .83 -> mở 1 luồng HTTP liên tục (bytes=startPos-) chống cắt giữa bài.
 * - Cách 4 (V35583_CACHE_LOCAL): Từ Cách 1 giữ nguyên nguồn .83 -> tải đệm trọn bài vào Cache rồi phát cục bộ.
 * - Cách 5 (V2026_HLS_512KB): Từ Cách 1 nâng cấp nguồn 2026 (WEB_SAFARI HLS + EMBED/TVHTML5/VR) + đệm trượt 512KB.
 * - Cách 6 (DIRECT_MP_HEADERS): Từ Cách 1 bỏ MediaDataSource trung gian -> MediaPlayer phát thẳng URL kèm User-Agent/Referer.
 */
object HiddenMusicPlayer {

    enum class HiddenMode(val label: String) {
        V35583_ORIGINAL("Cách 1-v3.55.83 GỐC"),
        V35583_RESILIENT_RANGE("Cách 2-Range 512KB + Retry5x"),
        V35583_CONTINUOUS("Cách 3-Luồng HTTP liên tục"),
        V35583_CACHE_LOCAL("Cách 4-Tải đệm Cache cục bộ"),
        V2026_HLS_512KB("Cách 5-Nguồn 2026 HLS/512KB"),
        DIRECT_MP_HEADERS("Cách 6-MediaPlayer trực tiếp"),
        PROGRESSIVE_STREAM_CACHE("Cách 7-Vừa phát vừa Cache (3+4)")
    }

    data class TrackItem(
        val id: String,
        val title: String,
        val artist: String,
        val sourceType: String, // "ZING" or "YT"
        val zingCode: String = ""
    )

    private data class ResolvedStream(
        val url: String,
        val userAgent: String,
        val referer: String,
        val tag: String,
        val contentLength: Long = -1L,
        val isHls: Boolean = false
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val requestGen = AtomicInteger(0)

    @Volatile private var appContext: Context? = null
    @Volatile private var mediaPlayer: MediaPlayer? = null
    @Volatile private var mediaSession: MediaSession? = null
    private var prepareWatchdogRunnable: Runnable? = null
    private var activeCacheFile: File? = null
    private const val MAX_CACHE_DOWNLOAD_BYTES = 16L * 1024L * 1024L
    @Volatile private var focusRequest: AudioFocusRequest? = null
    @Volatile private var isPrepared: Boolean = false
    @Volatile private var isPausedByUser: Boolean = false
    @Volatile private var ttsDuckVolume: Float? = null

    fun setTtsDuckVolume(volume: Float?) {
        ttsDuckVolume = volume?.coerceIn(0.0f, 1.0f)
        val v = ttsDuckVolume ?: 1.0f
        val mp = mediaPlayer ?: return
        runCatching {
            ioExecutor.execute { runCatching { mp.setVolume(v, v) } }
        }
    }
    @Volatile private var consecutiveErrors: Int = 0
    @Volatile private var activeHiddenMode: HiddenMode = HiddenMode.V35583_ORIGINAL

    private val queueLock = Any()
    private val queue = mutableListOf<TrackItem>()
    @Volatile private var queueIndex: Int = -1
    @Volatile private var currentTrack: TrackItem? = null

    @Volatile private var cachedVisitorData: String = ""

    private fun randomCpn(): String {
        val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        val rnd = java.security.SecureRandom()
        return buildString(16) { repeat(16) { append(chars[rnd.nextInt(chars.length)]) } }
    }

    private fun fetchFreshVisitorData(ua: String): String {
        if (cachedVisitorData.isNotBlank()) return cachedVisitorData
        return runCatching {
            val payload = JSONObject().apply {
                put("context", JSONObject().apply {
                    put("client", JSONObject().apply {
                        put("clientName", "VISIONOS")
                        put("clientVersion", "1.02")
                        put("hl", "vi")
                        put("gl", "VN")
                    })
                })
            }
            val req = Request.Builder()
                .url("https://youtubei.googleapis.com/youtubei/v1/visitor_id?prettyPrint=false")
                .header("User-Agent", ua)
                .header("X-YouTube-Client-Name", "101")
                .header("X-YouTube-Client-Version", "1.02")
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            SharedHttpClient.withTimeouts(3_500L, 4_000L).newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use ""
                val vd = JSONObject(resp.body?.string().orEmpty())
                    .optJSONObject("responseContext")
                    ?.optString("visitorData").orEmpty().trim()
                if (vd.isNotBlank()) cachedVisitorData = vd
                vd
            }
        }.getOrDefault("")
    }

    private const val UA_CHROME = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { change ->
        val mp = mediaPlayer ?: return@OnAudioFocusChangeListener
        runCatching {
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    mp.setVolume(0.30f, 0.30f)
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                    mp.setVolume(0.25f, 0.25f)
                }
                AudioManager.AUDIOFOCUS_GAIN -> {
                    mp.setVolume(1.0f, 1.0f)
                    if (isPrepared && !isPausedByUser && !mp.isPlaying) {
                        mp.start()
                        updateSessionState(PlaybackState.STATE_PLAYING)
                    }
                }
                AudioManager.AUDIOFOCUS_LOSS -> {
                    if (TtsAlertEngine.isAnyTtsSpeaking) {
                        mp.setVolume(0.30f, 0.30f)
                    } else {
                        // App giải trí khác (YouTube / TikTok / Spotify / Radio) chiếm AudioFocus vĩnh viễn -> tạm dừng hẳn để không phát đè
                        isPausedByUser = true
                        if (isPrepared && mp.isPlaying) {
                            mp.pause()
                        }
                        updateSessionState(PlaybackState.STATE_PAUSED)
                    }
                }
            }
        }
    }

    /**
     * OkHttpRangeMediaDataSource:
     * - Cách 1 (v3.55.83 GỐC): chunkSize = 256KB, maxRetries = 1.
     * - Cách 2 (V35583_RESILIENT_RANGE): chunkSize = 512KB, maxRetries = 5 với backoff khi sóng 4G yếu.
     */
    private class OkHttpRangeMediaDataSource(
        private val url: String,
        private val userAgent: String,
        private val referer: String,
        private val totalSize: Long,
        private val chunkSize: Int = 262_144,
        private val maxRetries: Int = 1,
        private val tag: String = "",
        private val onLog: ((String) -> Unit)? = null
    ) : MediaDataSource() {

        private var cacheStart: Long = -1L
        private var cacheData: ByteArray = ByteArray(0)
        @Volatile private var closed = false
        @Volatile private var loggedErr = false

        override fun getSize(): Long = totalSize

        @Synchronized
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (closed || size <= 0) return 0
            if (totalSize > 0L && position >= totalSize) return -1

            val maxToRead = if (totalSize > 0L) minOf(size.toLong(), totalSize - position).toInt() else size
            if (maxToRead <= 0) return -1

            if (cacheStart >= 0L && position >= cacheStart && position < cacheStart + cacheData.size) {
                val rel = (position - cacheStart).toInt()
                val avail = minOf(maxToRead, cacheData.size - rel)
                System.arraycopy(cacheData, rel, buffer, offset, avail)
                return avail
            }

            val endPos = if (totalSize > 0L) {
                minOf(position + chunkSize - 1L, totalSize - 1L)
            } else {
                position + chunkSize - 1L
            }

            for (attempt in 0 until maxRetries.coerceAtLeast(1)) {
                if (closed) return -1
                val reqBuilder = Request.Builder()
                    .url(url)
                    .header("User-Agent", userAgent)
                    .header("Range", "bytes=$position-$endPos")
                if (referer.isNotBlank()) { reqBuilder.header("Referer", referer); if (referer.contains("youtube.com")) reqBuilder.header("Origin", "https://www.youtube.com") }

                val bytes = runCatching {
                    SharedHttpClient.withTimeouts(6_000L, 10_000L).newCall(reqBuilder.get().build()).execute().use { resp ->
                        if (!resp.isSuccessful && resp.code != 206) {
                            if (!loggedErr) {
                                loggedErr = true
                                onLog?.invoke("   ↪ Đọc khúc Range [$tag] lỗi HTTP ${resp.code} tại byte $position")
                            }
                            return@use null
                        }
                        val raw = resp.body?.bytes() ?: return@use null
                        if (resp.code == 200 && position > 0L) {
                            if (position >= raw.size) return@use ByteArray(0)
                            raw.copyOfRange(position.toInt(), raw.size)
                        } else {
                            raw
                        }
                    }
                }.getOrNull()

                if (bytes != null && bytes.isNotEmpty()) {
                    cacheStart = position
                    cacheData = bytes
                    val avail = minOf(maxToRead, bytes.size)
                    System.arraycopy(bytes, 0, buffer, offset, avail)
                    return avail
                }
                if (attempt + 1 < maxRetries) {
                    runCatching { Thread.sleep(250L * (attempt + 1)) }
                }
            }
            return -1
        }

        override fun close() {
            closed = true
            cacheData = ByteArray(0)
            cacheStart = -1L
        }
    }


    /**
     * ProgressiveCacheMediaDataSource (Kết hợp Cách 3 + Cách 4):
     * - Mở 1 luồng HTTP liên tục (Cách 3) ghi thẳng vào file cache cục bộ (Cách 4).
     * - MediaPlayer đọc ngay từ những KB đầu tiên -> ra tiếng tức thì như Cách 3.
     * - Trong lúc nghe, luồng nền tải nốt trọn bài về máy -> mất sóng 4G giữa đường vẫn hát mượt hết bài.
     * - Tự nối lại (Range bytes=downloaded-) tối đa 5 lần nếu rớt mạng giữa chừng.
     * - Nếu MediaPlayer nhảy đọc đoạn cuối file (moov atom MP4/M4A) trước khi luồng tải tới, tự kéo Range nhỏ trả về ngay.
     */
    private class ProgressiveCacheMediaDataSource(
        private val cacheFile: File,
        private val url: String,
        private val userAgent: String,
        private val referer: String,
        private val origin: String,
        private val totalSize: Long,
        private val tag: String = "",
        private val onLog: ((String) -> Unit)? = null
    ) : MediaDataSource() {

        private val lock = Object()
        @Volatile private var downloadedBytes: Long = 0L
        @Volatile private var knownTotal: Long = totalSize
        @Volatile private var downloadFinished: Boolean = false
        @Volatile private var closed: Boolean = false
        @Volatile private var activeCall: okhttp3.Call? = null
        private var raf: java.io.RandomAccessFile? = null

        init {
            runCatching {
                cacheFile.parentFile?.mkdirs()
                if (cacheFile.exists()) cacheFile.delete()
                cacheFile.createNewFile()
            }
            val t = Thread({ runBackgroundDownload() }, "FadilProgCache")
            t.isDaemon = true
            t.start()
        }

        private fun runBackgroundDownload() {
            val client = SharedHttpClient.withTimeouts(6_000L, 12_000L)
            var retries = 0
            try {
                FileOutputStream(cacheFile, false).use { fos ->
                    while (!closed) {
                        val cur = downloadedBytes
                        val total = knownTotal
                        if (total > 0L && cur >= total) break
                        if (cur >= 16L * 1024L * 1024L) break

                        // Khúc đầu 256KB để ra tiếng ngay, các khúc sau 512KB có giới hạn Range rõ ràng (chống bị Zing/googlevideo chặn GET không Range)
                        val chunkLen = if (cur == 0L) 262_144L else 524_288L
                        val endPos = if (total > 0L) minOf(cur + chunkLen - 1L, total - 1L) else (cur + chunkLen - 1L)

                        val rb = Request.Builder()
                            .url(url)
                            .header("User-Agent", userAgent)
                            .header("Range", "bytes=$cur-$endPos")
                        if (referer.isNotBlank()) rb.header("Referer", referer)
                        if (origin.isNotBlank()) rb.header("Origin", origin)

                        val call = client.newCall(rb.get().build())
                        activeCall = call
                        var chunkBytes: ByteArray? = null
                        var respCode = 0
                        try {
                            call.execute().use { resp ->
                                respCode = resp.code
                                if (!resp.isSuccessful && resp.code != 206) {
                                    retries++
                                    return@use
                                }
                                val cr = resp.header("Content-Range").orEmpty()
                                if (cr.contains("/")) {
                                    val parsed = cr.substringAfter("/").trim().toLongOrNull() ?: -1L
                                    if (parsed > 0L) knownTotal = parsed
                                } else if (resp.code == 200 && cur == 0L) {
                                    val cl = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                                    if (cl > 0L) knownTotal = cl
                                }
                                val raw = resp.body?.bytes()
                                if (raw != null && raw.isNotEmpty()) {
                                    chunkBytes = if (resp.code == 200 && cur > 0L) {
                                        if (cur >= raw.size) ByteArray(0) else raw.copyOfRange(cur.toInt(), raw.size)
                                    } else raw
                                }
                            }
                        } catch (_: Throwable) {
                            if (!closed) retries++
                        } finally {
                            activeCall = null
                        }

                        val got = chunkBytes
                        if (got != null && got.isNotEmpty()) {
                            fos.write(got)
                            fos.flush()
                            retries = 0
                            synchronized(lock) {
                                downloadedBytes += got.size
                                lock.notifyAll()
                            }
                            if (respCode == 200) break
                        } else {
                            if (retries == 1 || retries >= 5) {
                                onLog?.invoke("   ↪ [Cách 7 Cache] Lỗi tải khúc byte $cur (HTTP $respCode, thử $retries/5)")
                            }
                            if (retries >= 5) break
                            runCatching { Thread.sleep(250L * retries) }
                        }
                    }
                }
            } catch (e: Throwable) {
                if (!closed) onLog?.invoke("   ↪ [Cách 7 Cache] Lỗi ghi file tạm: ${e.message?.take(60)}")
            } finally {
                synchronized(lock) {
                    downloadFinished = true
                    if (knownTotal <= 0L && downloadedBytes > 0L) knownTotal = downloadedBytes
                    lock.notifyAll()
                }
                if (!closed && downloadedBytes > 32_768L) {
                    onLog?.invoke("💾 [Cách 7] Đã đệm xong cục bộ [$tag]: ${downloadedBytes / 1024}KB")
                }
            }
        }

        private fun fetchTailRangeDirect(position: Long, size: Int): ByteArray? {
            val total = knownTotal
            val readLen = size.coerceIn(1, 262_144).toLong()
            val endPos = if (total > 0L) minOf(position + readLen - 1L, total - 1L) else (position + readLen - 1L)
            if (total > 0L && position >= total) return null
            val rb = Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .header("Range", "bytes=$position-$endPos")
            if (referer.isNotBlank()) rb.header("Referer", referer)
            if (origin.isNotBlank()) rb.header("Origin", origin)
            return runCatching {
                SharedHttpClient.withTimeouts(5_000L, 8_000L).newCall(rb.get().build()).execute().use { resp ->
                    if (!resp.isSuccessful && resp.code != 206) return@use null
                    resp.body?.bytes()
                }
            }.getOrNull()
        }

        override fun getSize(): Long = knownTotal

        @Synchronized
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (closed) return -1
            if (size <= 0) return 0
            val total = knownTotal
            if (total > 0L && position >= total) return -1

            // Nếu MediaPlayer nhảy đọc đoạn cuối (moov atom MP4/M4A) trước khi luồng tải tới -> kéo trực tiếp khúc Range nhỏ
            if (position > downloadedBytes + 262_144L && !downloadFinished) {
                val tail = fetchTailRangeDirect(position, size)
                if (tail != null && tail.isNotEmpty()) {
                    val avail = minOf(size, tail.size)
                    System.arraycopy(tail, 0, buffer, offset, avail)
                    return avail
                }
            }

            val deadline = System.currentTimeMillis() + 10_000L
            synchronized(lock) {
                while (!closed && downloadedBytes <= position && !downloadFinished) {
                    val rem = deadline - System.currentTimeMillis()
                    if (rem <= 0L) break
                    runCatching { lock.wait(minOf(100L, rem)) }
                }
            }
            if (closed) return -1
            val availBytes = downloadedBytes - position
            if (availBytes <= 0L) {
                // Fallback Range trực tiếp nếu luồng tải nền kết thúc sớm hoặc bị đứt
                val direct = fetchTailRangeDirect(position, size)
                if (direct != null && direct.isNotEmpty()) {
                    val avail = minOf(size, direct.size)
                    System.arraycopy(direct, 0, buffer, offset, avail)
                    return avail
                }
                return -1
            }

            return runCatching {
                val reader = raf ?: java.io.RandomAccessFile(cacheFile, "r").also { raf = it }
                reader.seek(position)
                val toRead = minOf(size.toLong(), availBytes).toInt()
                val n = reader.read(buffer, offset, toRead)
                if (n <= 0) -1 else n
            }.getOrDefault(-1)
        }

        override fun close() {
            closed = true
            runCatching { activeCall?.cancel() }
            synchronized(lock) { lock.notifyAll() }
            runCatching { raf?.close() }
            raf = null
            runCatching { cacheFile.delete() }
        }
    }

    /**
     * OkHttpStreamingMediaDataSource:
     * - continuousOpenStream = true (Cách 3): giữ 1 kết nối HTTP mở liên tục (bytes=startPos-) + thử lại 5 lần.
     * - continuousOpenStream = false (Cách 5): kéo trượt từng khúc Range 512KB + thử lại 5 lần.
     */
    private class OkHttpStreamingMediaDataSource(
        private val url: String,
        private val userAgent: String,
        private val referer: String,
        private val totalSize: Long,
        private val continuousOpenStream: Boolean
    ) : MediaDataSource() {

        private var activeResponse: Response? = null
        private var activeStream: BufferedInputStream? = null
        private var streamPos: Long = -1L
        @Volatile private var closed = false

        override fun getSize(): Long = totalSize

        private fun closeCurrentStream() {
            runCatching { activeStream?.close() }
            runCatching { activeResponse?.close() }
            activeStream = null
            activeResponse = null
            streamPos = -1L
        }

        private fun openStreamAt(startPos: Long): Boolean {
            closeCurrentStream()
            if (totalSize > 0L && startPos >= totalSize) return false
            val reqBuilder = Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .header("Connection", "keep-alive")
            if (continuousOpenStream) {
                reqBuilder.header("Range", "bytes=$startPos-")
            } else {
                val chunkBytes = 524_288L
                val endPos = if (totalSize > 0L) {
                    minOf(startPos + chunkBytes - 1L, totalSize - 1L)
                } else {
                    startPos + chunkBytes - 1L
                }
                reqBuilder.header("Range", "bytes=$startPos-$endPos")
            }
            if (referer.isNotBlank()) { reqBuilder.header("Referer", referer); if (referer.contains("youtube.com")) reqBuilder.header("Origin", "https://www.youtube.com") }
            val resp = runCatching {
                SharedHttpClient.withTimeouts(5_000L, 8_000L).newCall(reqBuilder.build()).execute()
            }.getOrNull() ?: return false

            if (!resp.isSuccessful && resp.code != 206) {
                runCatching { resp.close() }
                return false
            }
            val bodyStream = resp.body?.byteStream()
            if (bodyStream == null) {
                runCatching { resp.close() }
                return false
            }
            activeResponse = resp
            val buffered = BufferedInputStream(bodyStream, 65_536)
            activeStream = buffered
            if (startPos > 0L && resp.code == 200) {
                streamPos = 0L
                var toSkip = startPos
                val skipBuf = ByteArray(8_192)
                while (toSkip > 0L && !closed) {
                    val n = runCatching {
                        buffered.read(skipBuf, 0, minOf(skipBuf.size.toLong(), toSkip).toInt())
                    }.getOrDefault(-1)
                    if (n <= 0) {
                        closeCurrentStream()
                        return false
                    }
                    streamPos += n
                    toSkip -= n
                }
            } else {
                streamPos = startPos
            }
            return true
        }

        @Synchronized
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (closed || size <= 0) return 0
            if (totalSize > 0 && position >= totalSize) return -1

            val maxToRead = if (totalSize > 0) minOf(size.toLong(), totalSize - position).toInt() else size
            if (maxToRead <= 0) return -1

            for (attempt in 0 until 5) {
                if (closed) return -1

                val needReopen = activeStream == null ||
                    position < streamPos ||
                    (position - streamPos) > 131_072L

                if (needReopen) {
                    if (!openStreamAt(position)) {
                        runCatching { Thread.sleep(200L * (attempt + 1)) }
                        continue
                    }
                } else if (position > streamPos) {
                    var toSkip = position - streamPos
                    val skipBuf = ByteArray(8_192)
                    var skipFailed = false
                    while (toSkip > 0L && !closed) {
                        val n = runCatching {
                            activeStream?.read(skipBuf, 0, minOf(skipBuf.size.toLong(), toSkip).toInt()) ?: -1
                        }.getOrDefault(-1)
                        if (n <= 0) {
                            skipFailed = true
                            break
                        }
                        streamPos += n
                        toSkip -= n
                    }
                    if (skipFailed) {
                        closeCurrentStream()
                        runCatching { Thread.sleep(200L * (attempt + 1)) }
                        continue
                    }
                }

                val read = runCatching {
                    activeStream?.read(buffer, offset, maxToRead) ?: -1
                }.getOrDefault(-1)

                if (read > 0) {
                    streamPos += read
                    return read
                }

                closeCurrentStream()
                if (totalSize > 0 && position >= totalSize) return -1
                runCatching { Thread.sleep(250L * (attempt + 1)) }
            }
            return -1
        }

        override fun close() {
            closed = true
            closeCurrentStream()
        }
    }

    fun isActiveOrPlaying(): Boolean {
        return mediaPlayer != null && isPrepared && !isPausedByUser
    }

    fun hasActiveSession(): Boolean = mediaPlayer != null && currentTrack != null

    fun getCurrentTrackSummary(): String? {
        val t = currentTrack ?: return null
        return if (t.artist.isNotBlank()) "${t.title} - ${t.artist}" else t.title
    }

    fun handleMediaKey(keyCode: Int): Boolean {
        if (!hasActiveSession()) return false
        return when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP -> {
                pause()
                true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                resume()
                true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                if (isActiveOrPlaying()) pause() else resume()
                true
            }
            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                skipNext()
                true
            }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                skipPrevious()
                true
            }
            else -> false
        }
    }

    fun pause() {
        isPausedByUser = true
        runCatching {
            val mp = mediaPlayer
            if (mp != null && isPrepared && mp.isPlaying) {
                mp.pause()
                updateSessionState(PlaybackState.STATE_PAUSED)
            }
        }
    }

    fun resume() {
        isPausedByUser = false
        val ctx = appContext ?: return
        runCatching {
            val mp = mediaPlayer
            if (mp != null && isPrepared && !mp.isPlaying) {
                requestAudioFocus(ctx)
                mp.setVolume(1.0f, 1.0f)
                mp.start()
                updateSessionState(PlaybackState.STATE_PLAYING)
            }
        }
    }

    fun stop() {
        requestGen.incrementAndGet()
        isPausedByUser = true
        isPrepared = false
        currentTrack = null
        mainHandler.post {
            releasePlayerOnly()
            updateSessionState(PlaybackState.STATE_STOPPED)
            abandonAudioFocus()
        }
    }

    fun skipNext(onLog: ((String) -> Unit)? = null) {
        val ctx = appContext ?: return
        val nextTrack = synchronized(queueLock) {
            if (queue.isEmpty()) return
            queueIndex = (queueIndex + 1) % queue.size
            queue[queueIndex]
        }
        val gen = requestGen.incrementAndGet()
        val mode = activeHiddenMode
        ioExecutor.execute { resolveAndPlayTrack(ctx, nextTrack, gen, mode, onLog, allowAdvanceOnFail = true) }
    }

    fun skipPrevious(onLog: ((String) -> Unit)? = null) {
        val ctx = appContext ?: return
        val prevTrack = synchronized(queueLock) {
            if (queue.isEmpty()) return
            queueIndex = if (queueIndex <= 0) queue.lastIndex else queueIndex - 1
            queue[queueIndex]
        }
        val gen = requestGen.incrementAndGet()
        val mode = activeHiddenMode
        ioExecutor.execute { resolveAndPlayTrack(ctx, prevTrack, gen, mode, onLog, allowAdvanceOnFail = false) }
    }

    private fun resolveYouTubeCandidatesForMode(videoId: String, mode: HiddenMode, onLog: ((String) -> Unit)? = null): List<ResolvedStream> {
        return when (mode) {
            HiddenMode.V35583_ORIGINAL -> resolveYouTubeDirectAudioUrlsV35583Pure(videoId, onLog)
            HiddenMode.V2026_HLS_512KB -> resolveYouTubeDirectAudioUrlsV2026(videoId, onLog)
            HiddenMode.DIRECT_MP_HEADERS -> {
                val combined = mutableListOf<ResolvedStream>()
                combined.addAll(resolveYouTubeDirectAudioUrlsEnhanced(videoId, onLog))
                combined.addAll(resolveYouTubeDirectAudioUrlsV2026(videoId, onLog))
                combined
            }
            else -> resolveYouTubeDirectAudioUrlsEnhanced(videoId, onLog)
        }
    }

    fun playQueryHidden(
        context: Context,
        query: String,
        onLog: ((String) -> Unit)? = null,
        mode: HiddenMode = HiddenMode.V35583_ORIGINAL
    ) {
        val ctx = context.applicationContext
        appContext = ctx
        activeHiddenMode = mode
        ensureMediaSession(ctx)

        val cleanQ = query.trim().ifBlank { "nhạc trẻ Việt Nam hay nhất" }
        val gen = requestGen.incrementAndGet()
        isPausedByUser = false
        consecutiveErrors = 0
        onLog?.invoke("🎵 [${mode.label}] Đang tìm luồng nhạc ngầm cho '$cleanQ' (không mở UI)...")

        ioExecutor.execute {
            // 1. Luôn tìm bài hát trên Zing MP3 trước
            val zingTracks = runCatching { searchZingTracks(cleanQ) }.getOrDefault(emptyList())
            if (gen != requestGen.get()) return@execute

            if (zingTracks.isNotEmpty()) {
                for (zIdx in zingTracks.indices.take(3)) {
                    if (gen != requestGen.get()) return@execute
                    val candZ = zingTracks[zIdx]
                    if (zIdx == 0) {
                        onLog?.invoke("🎯 Khớp Zing MP3: '${candZ.title}'${if (candZ.artist.isNotBlank()) " - ${candZ.artist}" else ""} (${candZ.id})")
                    }
                    val zingStream = runCatching { resolveZingDirectAudioUrl(candZ) }.getOrNull()
                    if (gen != requestGen.get()) return@execute
                    if (zingStream != null) {
                        val verified = verifyStreamWithOkHttp(zingStream, mode, onLog)
                        if (gen != requestGen.get()) return@execute
                        if (verified != null) {
                            synchronized(queueLock) {
                                queue.clear()
                                queue.addAll(zingTracks)
                                queueIndex = zIdx
                            }
                            onLog?.invoke("⚡ Lấy được luồng MP3 trực tiếp từ Zing -> phát ngầm [${mode.label}]!")
                            startStreaming(ctx, candZ, verified, gen, mode, onLog)
                            return@execute
                        }
                    }
                }
                onLog?.invoke("ℹ️ Các bài Zing khớp đầu bị khóa VIP/token -> chuyển sang luồng Audio-Only ngầm cho '${zingTracks.first().title}'...")
            }

            // 2. Tầng 2: Luồng Audio-Only / Progressive MP4 chạy ẩn 100%
            val ytQuery = zingTracks.firstOrNull()?.let {
                if (it.artist.isNotBlank()) "${it.title} ${it.artist}" else it.title
            } ?: cleanQ
            val ytTracks = runCatching { searchYouTubeAudioTracks(ytQuery) }.getOrDefault(emptyList())
            if (gen != requestGen.get()) return@execute

            if (ytTracks.isEmpty()) {
                onLog?.invoke("❌ Không tìm thấy nguồn nhạc trực tuyến cho '$cleanQ'.")
                return@execute
            }

            synchronized(queueLock) {
                queue.clear()
                queue.addAll(ytTracks)
                queueIndex = 0
            }

            for (idx in ytTracks.indices.take(4)) {
                if (gen != requestGen.get()) return@execute
                val cand = ytTracks[idx]
                val candidates = runCatching { resolveYouTubeCandidatesForMode(cand.id, mode, onLog) }.getOrDefault(emptyList())
                for (stream in candidates) {
                    if (gen != requestGen.get()) return@execute
                    val verified = verifyStreamWithOkHttp(stream, mode, onLog)
                    if (verified != null) {
                        synchronized(queueLock) { queueIndex = idx }
                        val sizeLabel = if (verified.isHls) "HLS trực tiếp" else if (verified.contentLength > 0L) "${verified.contentLength / 1024}KB" else "stream"
                        onLog?.invoke("⚡ [${mode.label}] Phát ngầm [${verified.tag}]: '${cand.title}' ($sizeLabel)")
                        startStreaming(ctx, cand, verified, gen, mode, onLog)
                        return@execute
                    }
                }
            }
            onLog?.invoke("❌ [${mode.label}] Không lấy được luồng audio ẩn HTTP 200/206 hợp lệ cho '$cleanQ' (giữ nguyên ẩn 100%, không mở UI Zing/YouTube).")
        }
    }

    private fun verifyStreamWithOkHttp(
        stream: ResolvedStream,
        mode: HiddenMode,
        onLog: ((String) -> Unit)?
    ): ResolvedStream? {
        return runCatching {
            val reqBuilder = Request.Builder()
                .url(stream.url)
                .header("User-Agent", stream.userAgent)
                .apply { if (stream.referer.isNotBlank()) { header("Referer", stream.referer); if (stream.referer.contains("youtube.com")) header("Origin", "https://www.youtube.com") } }
            if (!stream.isHls) {
                val probeRange = if (mode == HiddenMode.V2026_HLS_512KB) "bytes=0-65535" else "bytes=0-1023"
                reqBuilder.header("Range", probeRange)
            }
            SharedHttpClient.withTimeouts(4_500L, 5_000L).newCall(reqBuilder.get().build()).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 206) {
                    onLog?.invoke("   ↪ Bỏ qua [${stream.tag}] (HTTP ${resp.code})")
                    return@use null
                }
                if (stream.isHls) {
                    val head = resp.body?.string().orEmpty().take(256)
                    if (!head.contains("#EXTM3U")) {
                        onLog?.invoke("   ↪ Bỏ qua [${stream.tag}] (không phải playlist HLS hợp lệ)")
                        return@use null
                    }
                    return@use stream.copy(contentLength = -1L, isHls = true)
                }
                val cr = resp.header("Content-Range").orEmpty()
                val total = if (cr.contains("/")) {
                    cr.substringAfter("/").trim().toLongOrNull() ?: -1L
                } else if (resp.code == 206) {
                    -1L
                } else {
                    resp.header("Content-Length")?.toLongOrNull() ?: -1L
                }
                stream.copy(contentLength = total)
            }
        }.getOrNull()
    }

    private fun resolveAndPlayTrack(
        ctx: Context,
        track: TrackItem,
        gen: Int,
        mode: HiddenMode,
        onLog: ((String) -> Unit)?,
        allowAdvanceOnFail: Boolean
    ) {
        if (gen != requestGen.get()) return
        val candidates = mutableListOf<ResolvedStream>()
        if (track.sourceType == "ZING") {
            runCatching { resolveZingDirectAudioUrl(track) }.getOrNull()?.let { candidates.add(it) }
            if (candidates.isEmpty()) {
                val q = if (track.artist.isNotBlank()) "${track.title} ${track.artist}" else track.title
                val yt = runCatching { searchYouTubeAudioTracks(q).firstOrNull() }.getOrNull()
                if (yt != null) {
                    candidates.addAll(runCatching { resolveYouTubeCandidatesForMode(yt.id, mode) }.getOrDefault(emptyList()))
                }
            }
        } else {
            candidates.addAll(runCatching { resolveYouTubeCandidatesForMode(track.id, mode) }.getOrDefault(emptyList()))
        }

        for (s in candidates) {
            if (gen != requestGen.get()) return
            val verified = verifyStreamWithOkHttp(s, mode, onLog)
            if (verified != null) {
                startStreaming(ctx, track, verified, gen, mode, onLog)
                return
            }
        }

        if (allowAdvanceOnFail) {
            val next = synchronized(queueLock) {
                if (queue.size <= 1) null else {
                    queueIndex = (queueIndex + 1) % queue.size
                    queue[queueIndex]
                }
            }
            if (next != null && next.id != track.id) {
                resolveAndPlayTrack(ctx, next, gen, mode, onLog, allowAdvanceOnFail = false)
            }
        }
    }

    private fun cancelPrepareWatchdog() {
        prepareWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        prepareWatchdogRunnable = null
    }

    private fun downloadTrackToCache(ctx: Context, stream: ResolvedStream, gen: Int, onLog: ((String) -> Unit)?): File? {
        if (stream.isHls || stream.contentLength > MAX_CACHE_DOWNLOAD_BYTES) return null
        return runCatching {
            val musicDir = File(ctx.cacheDir, "hidden_music").apply { mkdirs() }
            runCatching {
                musicDir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(2)?.forEach { it.delete() }
            }
            val ext = if (stream.tag.contains("128")) "mp3" else "m4a"
            val outFile = File(musicDir, "track_${gen}_${System.currentTimeMillis()}.$ext")
            val client = SharedHttpClient.withTimeouts(8_000L, 12_000L)
            val chunkBytes = 524_288L
            var offset = 0L
            var knownTotal = stream.contentLength
            val buf = ByteArray(32_768)

            FileOutputStream(outFile).use { fos ->
                while (true) {
                    if (gen != requestGen.get()) {
                        runCatching { outFile.delete() }
                        return@runCatching null
                    }
                    val reqBuilder = Request.Builder()
                        .url(stream.url)
                        .header("User-Agent", stream.userAgent)
                        .apply { if (stream.referer.isNotBlank()) { header("Referer", stream.referer); if (stream.referer.contains("youtube.com")) header("Origin", "https://www.youtube.com") } }
                    if (knownTotal > 0L) {
                        val end = minOf(offset + chunkBytes - 1L, knownTotal - 1L)
                        reqBuilder.header("Range", "bytes=$offset-$end")
                    } else {
                        reqBuilder.header("Range", "bytes=$offset-${offset + chunkBytes - 1L}")
                    }
                    var chunkRead = 0L
                    var gotFull200 = false
                    var failedCode = 0
                    client.newCall(reqBuilder.get().build()).execute().use { resp ->
                        if (!resp.isSuccessful && resp.code != 206) {
                            failedCode = resp.code
                            return@use
                        }
                        if (resp.code == 200) gotFull200 = true
                        val cr = resp.header("Content-Range").orEmpty()
                        if (cr.contains("/")) {
                            val parsed = cr.substringAfter("/").trim().toLongOrNull() ?: -1L
                            if (parsed > 0L) knownTotal = parsed
                        }
                        val body = resp.body ?: return@use
                        body.byteStream().use { ins ->
                            while (true) {
                                if (gen != requestGen.get()) {
                                    runCatching { outFile.delete() }
                                    return@runCatching null
                                }
                                val n = ins.read(buf)
                                if (n <= 0) break
                                chunkRead += n
                                if (offset + chunkRead > MAX_CACHE_DOWNLOAD_BYTES) {
                                    runCatching { outFile.delete() }
                                    return@runCatching null
                                }
                                fos.write(buf, 0, n)
                            }
                        }
                    }
                    if (failedCode != 0) {
                        onLog?.invoke("   ↪ Tải đệm Range [${stream.tag}] lỗi HTTP $failedCode")
                        runCatching { outFile.delete() }
                        return@runCatching null
                    }
                    offset += chunkRead
                    if (gotFull200 || chunkRead <= 0L) break
                    if (knownTotal > 0L && offset >= knownTotal) break
                    if (knownTotal <= 0L && chunkRead < chunkBytes) break
                }
            }
            if (offset < 32_768L) {
                onLog?.invoke("   ↪ File [${stream.tag}] quá nhỏ (${offset}B) -> bỏ qua")
                runCatching { outFile.delete() }
                return@runCatching null
            }
            outFile
        }.getOrNull()
    }

    private fun startStreaming(
        ctx: Context,
        track: TrackItem,
        stream: ResolvedStream,
        gen: Int,
        mode: HiddenMode,
        onLog: ((String) -> Unit)?
    ) {
        val cachedFile = if (mode == HiddenMode.V35583_CACHE_LOCAL && !stream.isHls) {
            downloadTrackToCache(ctx, stream, gen, onLog)
        } else {
            null
        }
        if (gen != requestGen.get()) {
            runCatching { cachedFile?.delete() }
            return
        }
        if (cachedFile != null) {
            onLog?.invoke("💾 Đã đệm cục bộ [${stream.tag}]: ${cachedFile.length() / 1024}KB -> phát tức thì!")
        }

        mainHandler.post {
            if (gen != requestGen.get()) {
                runCatching { cachedFile?.delete() }
                return@post
            }
            cancelPrepareWatchdog()
            releasePlayerOnly()
            activeCacheFile = cachedFile
            currentTrack = track
            isPrepared = false
            requestAudioFocus(ctx)
            updateSessionMetadata(track)
            updateSessionState(PlaybackState.STATE_BUFFERING)

            val mp = MediaPlayer()
            mediaPlayer = mp
            runCatching {
                mp.setWakeMode(ctx, PowerManager.PARTIAL_WAKE_LOCK)
                mp.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                if (cachedFile != null && cachedFile.exists()) {
                    mp.setDataSource(cachedFile.absolutePath)
                } else if (mode == HiddenMode.DIRECT_MP_HEADERS || stream.isHls || stream.contentLength <= 0L) {
                    val headers = HashMap<String, String>().apply {
                        put("User-Agent", stream.userAgent)
                        if (stream.referer.isNotBlank()) { put("Referer", stream.referer); if (stream.referer.contains("youtube.com")) put("Origin", "https://www.youtube.com") }
                    }
                    mp.setDataSource(ctx, Uri.parse(stream.url), headers)
                } else {
                    val ds: MediaDataSource = when (mode) {
                        HiddenMode.V35583_ORIGINAL ->
                            OkHttpRangeMediaDataSource(stream.url, stream.userAgent, stream.referer, stream.contentLength, chunkSize = 262_144, maxRetries = 1, tag = stream.tag, onLog = onLog)
                        HiddenMode.V35583_RESILIENT_RANGE ->
                            OkHttpRangeMediaDataSource(stream.url, stream.userAgent, stream.referer, stream.contentLength, chunkSize = 524_288, maxRetries = 5, tag = stream.tag, onLog = onLog)
                        HiddenMode.V35583_CONTINUOUS ->
                            OkHttpStreamingMediaDataSource(stream.url, stream.userAgent, stream.referer, stream.contentLength, continuousOpenStream = true)
                        HiddenMode.PROGRESSIVE_STREAM_CACHE -> {
                            val musicDir = File(ctx.cacheDir, "hidden_music").apply { mkdirs() }
                            runCatching { musicDir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(2)?.forEach { it.delete() } }
                            val ext = if (stream.tag.contains("128")) "mp3" else "m4a"
                            val progFile = File(musicDir, "prog_${gen}_${System.currentTimeMillis()}.$ext")
                            val origin = if (stream.referer.contains("youtube.com")) "https://www.youtube.com" else ""
                            ProgressiveCacheMediaDataSource(progFile, stream.url, stream.userAgent, stream.referer, origin, stream.contentLength, stream.tag, onLog)
                        }
                        else ->
                            OkHttpStreamingMediaDataSource(stream.url, stream.userAgent, stream.referer, stream.contentLength, continuousOpenStream = false)
                    }
                    mp.setDataSource(ds)
                }

                val watchdogMs = if (mode == HiddenMode.V35583_ORIGINAL) 10_000L else 7_000L
                val watchdog = Runnable {
                    if (gen != requestGen.get() || mediaPlayer !== mp || isPrepared) return@Runnable
                    onLog?.invoke("⏱️ Quá hạn chuẩn bị [${stream.tag}] (${watchdogMs / 1000.0}s) -> tự chuyển bài tiếp...")
                    consecutiveErrors++
                    if (consecutiveErrors <= 2) {
                        skipNext(onLog)
                    } else {
                        releasePlayerOnly()
                        updateSessionState(PlaybackState.STATE_ERROR)
                    }
                }
                prepareWatchdogRunnable = watchdog
                mainHandler.postDelayed(watchdog, watchdogMs)

                mp.setOnPreparedListener { player ->
                    if (gen != requestGen.get() || mediaPlayer !== player) {
                        runCatching { player.release() }
                        return@setOnPreparedListener
                    }
                    cancelPrepareWatchdog()
                    isPrepared = true
                    consecutiveErrors = 0
                    val initVol = ttsDuckVolume ?: 1.0f
                    player.setVolume(initVol, initVol)
                    if (!isPausedByUser) {
                        player.start()
                        updateSessionState(PlaybackState.STATE_PLAYING)
                        onLog?.invoke("✅ ĐANG PHÁT ẨN 100% [${mode.label} | ${stream.tag}]: '${track.title}'${if (track.artist.isNotBlank()) " - ${track.artist}" else ""}")
                    }
                }
                mp.setOnCompletionListener {
                    if (gen != requestGen.get()) return@setOnCompletionListener
                    cancelPrepareWatchdog()
                    onLog?.invoke("⏭️ Hết bài '${track.title}' -> tự chuyển bài tiếp theo...")
                    skipNext(onLog)
                }
                mp.setOnErrorListener { _, what, extra ->
                    if (gen != requestGen.get()) return@setOnErrorListener true
                    cancelPrepareWatchdog()
                    isPrepared = false
                    consecutiveErrors++
                    if (consecutiveErrors <= 2) {
                        onLog?.invoke("⚠️ Đứt luồng [${stream.tag}] ($what/$extra) -> tự chuyển bài tiếp ($consecutiveErrors/2)...")
                        skipNext(onLog)
                    } else {
                        onLog?.invoke("❌ Lỗi phát luồng liên tiếp [$what/$extra] -> tạm dừng.")
                        updateSessionState(PlaybackState.STATE_ERROR)
                    }
                    true
                }
                mp.prepareAsync()
            }.onFailure { err ->
                cancelPrepareWatchdog()
                onLog?.invoke("❌ Không mở được MediaPlayer: ${err.message}")
                releasePlayerOnly()
                updateSessionState(PlaybackState.STATE_ERROR)
            }
        }
    }

    private fun releasePlayerOnly() {
        cancelPrepareWatchdog()
        val old = mediaPlayer
        mediaPlayer = null
        isPrepared = false
        if (old != null) {
            runCatching { old.stop() }
            runCatching { old.reset() }
            runCatching { old.release() }
        }
    }

    private fun ensureMediaSession(ctx: Context) {
        if (mediaSession != null) return
        mainHandler.post {
            if (mediaSession != null) return@post
            runCatching {
                val ms = MediaSession(ctx, "FadilHiddenMusic")
                ms.setCallback(object : MediaSession.Callback() {
                    override fun onPlay() { resume() }
                    override fun onPause() { pause() }
                    override fun onStop() { stop() }
                    override fun onSkipToNext() { skipNext() }
                    override fun onSkipToPrevious() { skipPrevious() }
                })
                ms.isActive = true
                mediaSession = ms
            }
        }
    }

    private fun updateSessionMetadata(track: TrackItem) {
        val ms = mediaSession ?: return
        runCatching {
            val md = MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, track.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, track.artist.ifBlank { "Fadil HUD Music" })
                .build()
            ms.setMetadata(md)
        }
    }

    private fun updateSessionState(state: Int) {
        val ms = mediaSession ?: return
        runCatching {
            val actions = PlaybackState.ACTION_PLAY or
                PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_STOP or
                PlaybackState.ACTION_SKIP_TO_NEXT or
                PlaybackState.ACTION_SKIP_TO_PREVIOUS
            val pos = runCatching { if (isPrepared) (mediaPlayer?.currentPosition?.toLong() ?: 0L) else 0L }.getOrDefault(0L)
            val pb = PlaybackState.Builder()
                .setActions(actions)
                .setState(state, pos, if (state == PlaybackState.STATE_PLAYING) 1.0f else 0.0f)
                .build()
            ms.setPlaybackState(pb)
            ms.isActive = state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING || state == PlaybackState.STATE_PAUSED
        }
    }

    private fun requestAudioFocus(ctx: Context) {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setOnAudioFocusChangeListener(focusChangeListener)
                    .build()
                focusRequest = req
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(focusChangeListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
            }
        }
    }

    private fun abandonAudioFocus() {
        val ctx = appContext ?: return
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { am.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(focusChangeListener)
            }
        }
    }

    private fun searchZingTracks(query: String): List<TrackItem> {
        val normZingQ = query.replace(Regex("(?i)\\bmtp\\b"), "M-TP")
        val encoded = URLEncoder.encode(normZingQ, "UTF-8")
        val client = SharedHttpClient.withTimeouts(6_000L, 6_000L)
        val req = Request.Builder()
            .url("https://ac.mp3.zing.vn/complete?type=song&num=10&query=$encoded")
            .header("User-Agent", UA_CHROME)
            .header("Referer", "https://zingmp3.vn/")
            .get()
            .build()
        val out = mutableListOf<TrackItem>()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val raw = resp.body?.string().orEmpty()
            val rootObj = JSONObject(raw)
            val dataArr = rootObj.optJSONArray("data") ?: return emptyList()
            for (i in 0 until dataArr.length()) {
                val songs = dataArr.optJSONObject(i)?.optJSONArray("song") ?: continue
                for (k in 0 until songs.length()) {
                    val s = songs.optJSONObject(k) ?: continue
                    val id = s.optString("id").trim()
                    if (id.isBlank()) continue
                    val title = s.optString("name").trim().ifBlank { query }
                    val artist = s.optString("artist").trim()
                    out.add(TrackItem(id = id, title = title, artist = artist, sourceType = "ZING"))
                }
            }
        }
        return out
    }

    private fun resolveZingDirectAudioUrl(track: TrackItem): ResolvedStream? {
        val client = SharedHttpClient.withTimeouts(6_000L, 6_000L)
        val infoReq = Request.Builder()
            .url("https://mp3.zing.vn/xhr/media/get-info?type=audio&id=${track.id}")
            .header("User-Agent", UA_CHROME)
            .header("Referer", "https://mp3.zing.vn/")
            .get()
            .build()
        var code = track.zingCode
        runCatching {
            client.newCall(infoReq).execute().use { resp ->
                if (resp.isSuccessful) {
                    val json = JSONObject(resp.body?.string().orEmpty())
                    val data = json.optJSONObject("data")
                    val directSrc = data?.optJSONObject("source")?.optString("128").orEmpty().trim()
                    if (directSrc.length > 10 && directSrc != "VIP") {
                        val u = if (directSrc.startsWith("//")) "https:$directSrc" else directSrc
                        return ResolvedStream(u, UA_CHROME, "https://zingmp3.vn/", "Zing-128")
                    }
                    if (code.isBlank()) {
                        code = data?.optString("code").orEmpty().trim()
                    }
                }
            }
        }
        if (code.isBlank()) return null

        val srcReq = Request.Builder()
            .url("https://mp3.zing.vn/xhr/media/get-source?type=audio&key=$code")
            .header("User-Agent", UA_CHROME)
            .header("Referer", "https://mp3.zing.vn/")
            .get()
            .build()
        client.newCall(srcReq).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val json = JSONObject(resp.body?.string().orEmpty())
            val src = json.optJSONObject("data")?.optJSONObject("source")?.optString("128").orEmpty().trim()
            if (src.length > 10 && src != "VIP") {
                val u = if (src.startsWith("//")) "https:$src" else src
                return ResolvedStream(u, UA_CHROME, "https://zingmp3.vn/", "Zing-128")
            }
        }
        return null
    }

    private fun searchYouTubeAudioTracks(query: String): List<TrackItem> {
        val client = SharedHttpClient.withTimeouts(4_000L, 4_000L)
        val payload = JSONObject().apply {
            put("query", query)
            put("context", JSONObject().apply {
                put("client", JSONObject().apply {
                    put("clientName", "WEB")
                    put("clientVersion", "2.20250101.00.00")
                    put("hl", "vi")
                    put("gl", "VN")
                })
            })
        }
        val req = Request.Builder()
            .url("https://www.youtube.com/youtubei/v1/search?prettyPrint=false")
            .header("User-Agent", UA_CHROME)
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        val out = mutableListOf<TrackItem>()
        val seen = HashSet<String>()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val raw = resp.body?.string().orEmpty()
            val vdMatch = Regex(""""visitorData":"([^"]+)"""").find(raw)
            if (vdMatch != null && vdMatch.groupValues[1].isNotBlank()) {
                cachedVisitorData = vdMatch.groupValues[1]
            }
            val regex = Regex(""""videoRenderer":\{"videoId":"([A-Za-z0-9_-]{11})".*?"title":\{"runs":\[\{"text":"([^"]+)"""")
            for (m in regex.findAll(raw)) {
                val vid = m.groupValues[1]
                if (!seen.add(vid)) continue
                val title = m.groupValues[2]
                    .replace("\\u0026", "&")
                    .replace("\\\"", "\"")
                    .trim()
                out.add(TrackItem(id = vid, title = title, artist = "Audio Ngầm", sourceType = "YT"))
                if (out.size >= 8) break
            }
            if (out.isEmpty()) {
                val idRegex = Regex(""""videoId":"([A-Za-z0-9_-]{11})"""")
                for (m in idRegex.findAll(raw)) {
                    val vid = m.groupValues[1]
                    if (!seen.add(vid)) continue
                    out.add(TrackItem(id = vid, title = query, artist = "Audio Ngầm", sourceType = "YT"))
                    if (out.size >= 6) break
                }
            }
        }
        return out
    }

    private fun resolveYouTubeVisionOs(
        videoId: String,
        preferHlsFirst: Boolean = false,
        onLog: ((String) -> Unit)? = null
    ): List<ResolvedStream> {
        val client = SharedHttpClient.withTimeouts(5_000L, 6_000L)
        val uaVision = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15"
        val vd = fetchFreshVisitorData(uaVision)
        val results = mutableListOf<ResolvedStream>()
        runCatching {
            val payload = JSONObject().apply {
                put("videoId", videoId)
                put("cpn", randomCpn())
                put("contentCheckOk", true)
                put("racyCheckOk", true)
                put("context", JSONObject().apply {
                    put("client", JSONObject().apply {
                        put("clientName", "VISIONOS")
                        put("clientVersion", "1.02")
                        put("deviceMake", "Apple")
                        put("deviceModel", "RealityDevice17,1")
                        put("osName", "visionOS")
                        put("osVersion", "26.5.23O471")
                        put("userAgent", uaVision)
                        if (vd.isNotBlank()) put("visitorData", vd)
                        put("hl", "vi")
                        put("gl", "VN")
                    })
                })
            }
            val rb = Request.Builder()
                .url("https://youtubei.googleapis.com/youtubei/v1/player?prettyPrint=false")
                .header("User-Agent", uaVision)
                .header("X-YouTube-Client-Name", "101")
                .header("X-YouTube-Client-Version", "1.02")
                .header("Origin", "https://www.youtube.com")
                .header("Referer", "https://www.youtube.com/")
            if (vd.isNotBlank()) rb.header("X-Goog-Visitor-Id", vd)
            val req = rb.post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    onLog?.invoke("   ↪ [VISIONOS] HTTP ${resp.code}")
                    return@use
                }
                val rootJson = JSONObject(resp.body?.string().orEmpty())
                val status = rootJson.optJSONObject("playabilityStatus")?.optString("status").orEmpty()
                val sd = rootJson.optJSONObject("streamingData")
                if (sd == null) {
                    val reason = rootJson.optJSONObject("playabilityStatus")?.optString("reason").orEmpty().take(60)
                    onLog?.invoke("   ↪ [VISIONOS] status=$status ${if (reason.isNotBlank()) "($reason)" else "(no streamingData)"}")
                    return@use
                }
                val hls = sd.optString("hlsManifestUrl").trim()
                if (preferHlsFirst && hls.startsWith("http")) {
                    results.add(ResolvedStream(hls, uaVision, "https://www.youtube.com/", "VISIONOS-hls", isHls = true))
                }
                val adaptive = sd.optJSONArray("adaptiveFormats")
                if (adaptive != null) {
                    for (i in 0 until adaptive.length()) {
                        val f = adaptive.optJSONObject(i) ?: continue
                        val mime = f.optString("mimeType").lowercase(Locale.ROOT)
                        val u = f.optString("url").trim()
                        if (u.isNotBlank() && mime.startsWith("audio/mp4")) {
                            results.add(ResolvedStream(u, uaVision, "https://www.youtube.com/", "VISIONOS-m4a"))
                            break
                        }
                    }
                }
                if (!preferHlsFirst && hls.startsWith("http")) {
                    results.add(ResolvedStream(hls, uaVision, "https://www.youtube.com/", "VISIONOS-hls", isHls = true))
                }
                val formats = sd.optJSONArray("formats")
                if (formats != null) {
                    for (i in 0 until formats.length()) {
                        val f = formats.optJSONObject(i) ?: continue
                        val mime = f.optString("mimeType").lowercase(Locale.ROOT)
                        val u = f.optString("url").trim()
                        if (u.isNotBlank() && mime.contains("mp4")) {
                            results.add(ResolvedStream(u, uaVision, "https://www.youtube.com/", "VISIONOS-mp4"))
                            break
                        }
                    }
                }
                if (results.isEmpty()) {
                    onLog?.invoke("   ↪ [VISIONOS] status=$status nhưng không có URL trực tiếp (cipher/SABR)")
                }
            }
        }.onFailure { err ->
            onLog?.invoke("   ↪ [VISIONOS] lỗi mạng: ${err.message?.take(60)}")
        }
        return results
    }

    /**
     * NGUYÊN BẢN 100% v3.55.83 (KHÔNG VISIONOS, KHÔNG visitorData/cpn, KHÔNG đổi endpoint):
     * Đúng 3 client gốc của bản .83: ANDROID_VR 1.60.19 -> IOS 19.45.4 -> ANDROID 19.45.38
     * tại https://www.youtube.com/youtubei/v1/player?prettyPrint=false.
     * Chỉ đọc thêm status để in log đối chứng khi Lab Test chạy Cách 1.
     */
    private fun resolveYouTubeDirectAudioUrlsV35583Pure(
        videoId: String,
        onLog: ((String) -> Unit)? = null
    ): List<ResolvedStream> {
        val client = SharedHttpClient.withTimeouts(5_000L, 5_500L)
        val results = mutableListOf<ResolvedStream>()
        val clients = listOf(
            Triple("ANDROID_VR", "1.60.19", "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"),
            Triple("IOS", "19.45.4", "com.google.ios.youtube/19.45.4 (iPhone16,2; U; CPU iOS 18_1_0 like Mac OS X;)"),
            Triple("ANDROID", "19.45.38", "com.google.android.youtube/19.45.38 (Linux; U; Android 14) gzip")
        )
        for ((cName, cVer, ua) in clients) {
            runCatching {
                val payload = JSONObject().apply {
                    put("videoId", videoId)
                    put("contentCheckOk", true)
                    put("racyCheckOk", true)
                    put("context", JSONObject().apply {
                        put("client", JSONObject().apply {
                            put("clientName", cName)
                            put("clientVersion", cVer)
                            put("hl", "vi")
                            put("gl", "VN")
                            if (cName == "ANDROID_VR") {
                                put("deviceMake", "Oculus")
                                put("deviceModel", "Quest 3")
                                put("osName", "Android")
                                put("osVersion", "12L")
                                put("androidSdkVersion", 32)
                            } else if (cName == "IOS") {
                                put("deviceMake", "Apple")
                                put("deviceModel", "iPhone16,2")
                                put("osName", "iOS")
                                put("osVersion", "18.1.0")
                            } else {
                                put("androidSdkVersion", 34)
                            }
                        })
                    })
                }
                val reqBuilder = Request.Builder()
                    .url("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
                    .header("User-Agent", ua)
                if (cName == "ANDROID_VR") {
                    reqBuilder.header("X-YouTube-Client-Name", "28")
                    reqBuilder.header("X-YouTube-Client-Version", cVer)
                } else if (cName == "IOS") {
                    reqBuilder.header("X-YouTube-Client-Name", "5")
                    reqBuilder.header("X-YouTube-Client-Version", cVer)
                }
                val req = reqBuilder
                    .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        onLog?.invoke("   ↪ [Gốc.83 $cName] HTTP ${resp.code}")
                        return@use
                    }
                    val rootJson = JSONObject(resp.body?.string().orEmpty())
                    val status = rootJson.optJSONObject("playabilityStatus")?.optString("status").orEmpty()
                    val sd = rootJson.optJSONObject("streamingData")
                    if (sd == null) {
                        val reason = rootJson.optJSONObject("playabilityStatus")?.optString("reason").orEmpty().take(50)
                        onLog?.invoke("   ↪ [Gốc.83 $cName] status=$status ${if (reason.isNotBlank()) "($reason)" else "(no streamingData)"}")
                        return@use
                    }
                    val adaptive = sd.optJSONArray("adaptiveFormats")
                    if (adaptive != null) {
                        for (i in 0 until adaptive.length()) {
                            val f = adaptive.optJSONObject(i) ?: continue
                            val mime = f.optString("mimeType").lowercase(Locale.ROOT)
                            val u = f.optString("url").trim()
                            if (u.isNotBlank() && mime.startsWith("audio/mp4")) {
                                results.add(ResolvedStream(u, ua, "", "$cName-m4a"))
                                break
                            }
                        }
                    }
                    val formats = sd.optJSONArray("formats")
                    if (formats != null) {
                        for (i in 0 until formats.length()) {
                            val f = formats.optJSONObject(i) ?: continue
                            val mime = f.optString("mimeType").lowercase(Locale.ROOT)
                            val u = f.optString("url").trim()
                            if (u.isNotBlank() && mime.contains("mp4")) {
                                results.add(ResolvedStream(u, ua, "", "$cName-mp4"))
                                break
                            }
                        }
                    }
                }
            }.onFailure { err ->
                onLog?.invoke("   ↪ [Gốc.83 $cName] lỗi mạng: ${err.message?.take(50)}")
            }
            if (results.size >= 4) break
        }
        return results
    }

    private fun resolveYouTubeDirectAudioUrlsEnhanced(
        videoId: String,
        onLog: ((String) -> Unit)? = null
    ): List<ResolvedStream> {
        val client = SharedHttpClient.withTimeouts(5_000L, 5_500L)
        val vd = fetchFreshVisitorData(UA_CHROME)
        val results = mutableListOf<ResolvedStream>()
        // Ưu tiên VISIONOS (client 101 v1.02 - youtubei.googleapis.com + visitorData + cpn)
        results.addAll(resolveYouTubeVisionOs(videoId, preferHlsFirst = false, onLog = onLog))
        if (results.isNotEmpty()) return results

        val clients = listOf(
            Triple("IOS", "21.03.2", "com.google.ios.youtube/21.03.2 (iPhone16,2; U; CPU iOS 18_7_2 like Mac OS X;)"),
            Triple("ANDROID", "21.26.364", "com.google.android.youtube/21.26.364 (Linux; U; Android 14) gzip"),
            Triple("ANDROID_VR", "1.65.10", "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip")
        )
        for ((cName, cVer, ua) in clients) {
            runCatching {
                val payload = JSONObject().apply {
                    put("videoId", videoId)
                    put("cpn", randomCpn())
                    put("contentCheckOk", true)
                    put("racyCheckOk", true)
                    put("context", JSONObject().apply {
                        put("client", JSONObject().apply {
                            put("clientName", cName)
                            put("clientVersion", cVer)
                            if (vd.isNotBlank()) put("visitorData", vd)
                            put("hl", "vi")
                            put("gl", "VN")
                            if (cName == "ANDROID_VR") {
                                put("deviceMake", "Oculus")
                                put("deviceModel", "Quest 3")
                                put("osName", "Android")
                                put("osVersion", "12L")
                                put("androidSdkVersion", 32)
                            } else if (cName == "IOS") {
                                put("deviceMake", "Apple")
                                put("deviceModel", "iPhone16,2")
                                put("osName", "iOS")
                                put("osVersion", "18.7.2")
                            } else {
                                put("androidSdkVersion", 34)
                            }
                        })
                    })
                }
                val reqBuilder = Request.Builder()
                    .url("https://youtubei.googleapis.com/youtubei/v1/player?prettyPrint=false")
                    .header("User-Agent", ua)
                if (vd.isNotBlank()) reqBuilder.header("X-Goog-Visitor-Id", vd)
                if (cName == "ANDROID_VR") {
                    reqBuilder.header("X-YouTube-Client-Name", "28")
                    reqBuilder.header("X-YouTube-Client-Version", cVer)
                } else if (cName == "IOS") {
                    reqBuilder.header("X-YouTube-Client-Name", "5")
                    reqBuilder.header("X-YouTube-Client-Version", cVer)
                } else {
                    reqBuilder.header("X-YouTube-Client-Name", "3")
                    reqBuilder.header("X-YouTube-Client-Version", cVer)
                }
                val req = reqBuilder
                    .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        onLog?.invoke("   ↪ [$cName] HTTP ${resp.code}")
                        return@use
                    }
                    val rootJson = JSONObject(resp.body?.string().orEmpty())
                    val status = rootJson.optJSONObject("playabilityStatus")?.optString("status").orEmpty()
                    val sd = rootJson.optJSONObject("streamingData")
                    if (sd == null) {
                        val reason = rootJson.optJSONObject("playabilityStatus")?.optString("reason").orEmpty().take(50)
                        onLog?.invoke("   ↪ [$cName] status=$status ${if (reason.isNotBlank()) "($reason)" else ""}")
                        return@use
                    }
                    val hls = sd.optString("hlsManifestUrl").trim()
                    if (hls.startsWith("http")) {
                        results.add(ResolvedStream(hls, ua, "", "$cName-hls", isHls = true))
                    }
                    val adaptive = sd.optJSONArray("adaptiveFormats")
                    if (adaptive != null) {
                        for (i in 0 until adaptive.length()) {
                            val f = adaptive.optJSONObject(i) ?: continue
                            val mime = f.optString("mimeType").lowercase(Locale.ROOT)
                            val u = f.optString("url").trim()
                            if (u.isNotBlank() && mime.startsWith("audio/mp4")) {
                                results.add(ResolvedStream(u, ua, "", "$cName-m4a"))
                                break
                            }
                        }
                    }
                    val formats = sd.optJSONArray("formats")
                    if (formats != null) {
                        for (i in 0 until formats.length()) {
                            val f = formats.optJSONObject(i) ?: continue
                            val mime = f.optString("mimeType").lowercase(Locale.ROOT)
                            val u = f.optString("url").trim()
                            if (u.isNotBlank() && mime.contains("mp4")) {
                                results.add(ResolvedStream(u, ua, "", "$cName-mp4"))
                                break
                            }
                        }
                    }
                }
            }
            if (results.size >= 4) break
        }
        return results
    }

    private fun resolveYouTubeDirectAudioUrlsV2026(videoId: String, onLog: ((String) -> Unit)? = null): List<ResolvedStream> {
        val client = SharedHttpClient.withTimeouts(4_500L, 5_000L)
        val uaSafari = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.6 Safari/605.1.15"
        val uaVr = "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"
        val results = mutableListOf<ResolvedStream>()
        results.addAll(resolveYouTubeVisionOs(videoId, preferHlsFirst = true, onLog = onLog))

        runCatching {
            val payload = JSONObject().apply {
                put("videoId", videoId)
                put("contentCheckOk", true)
                put("racyCheckOk", true)
                put("context", JSONObject().apply {
                    put("client", JSONObject().apply {
                        put("clientName", "WEB_SAFARI")
                        put("clientVersion", "2.20260101.00.00")
                        put("userAgent", uaSafari)
                        put("hl", "vi")
                        put("gl", "VN")
                    })
                })
            }
            val req = Request.Builder()
                .url("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
                .header("User-Agent", uaSafari)
                .header("Origin", "https://www.youtube.com")
                .header("Referer", "https://www.youtube.com/")
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use
                val sd = JSONObject(resp.body?.string().orEmpty()).optJSONObject("streamingData") ?: return@use
                val hls = sd.optString("hlsManifestUrl").trim()
                if (hls.startsWith("http")) {
                    results.add(ResolvedStream(hls, uaSafari, "https://www.youtube.com/", "SAFARI-hls", isHls = true))
                }
            }
        }

        val embedClients = listOf(
            Triple("WEB_EMBEDDED_PLAYER", "1.20260101.01.00", UA_CHROME),
            Triple("TVHTML5_SIMPLY_EMBEDDED_PLAYER", "2.0", UA_CHROME)
        )
        for ((cName, cVer, ua) in embedClients) {
            runCatching {
                val payload = JSONObject().apply {
                    put("videoId", videoId)
                    put("contentCheckOk", true)
                    put("racyCheckOk", true)
                    put("context", JSONObject().apply {
                        put("client", JSONObject().apply {
                            put("clientName", cName)
                            put("clientVersion", cVer)
                            put("hl", "vi")
                            put("gl", "VN")
                        })
                        put("thirdParty", JSONObject().apply {
                            put("embedUrl", "https://www.google.com/")
                        })
                    })
                }
                val req = Request.Builder()
                    .url("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
                    .header("User-Agent", ua)
                    .header("Origin", "https://www.youtube.com")
                    .header("Referer", "https://www.youtube.com/")
                    .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val sd = JSONObject(resp.body?.string().orEmpty()).optJSONObject("streamingData") ?: return@use
                    val formats = sd.optJSONArray("formats")
                    if (formats != null) {
                        for (i in 0 until formats.length()) {
                            val f = formats.optJSONObject(i) ?: continue
                            val mime = f.optString("mimeType").lowercase(Locale.ROOT)
                            val u = f.optString("url").trim()
                            if (u.isNotBlank() && mime.contains("mp4")) {
                                results.add(ResolvedStream(u, ua, "https://www.youtube.com/", "${cName.take(8)}-mp4"))
                                break
                            }
                        }
                    }
                    val adaptive = sd.optJSONArray("adaptiveFormats")
                    if (adaptive != null) {
                        for (i in 0 until adaptive.length()) {
                            val f = adaptive.optJSONObject(i) ?: continue
                            val mime = f.optString("mimeType").lowercase(Locale.ROOT)
                            val u = f.optString("url").trim()
                            if (u.isNotBlank() && mime.startsWith("audio/mp4")) {
                                results.add(ResolvedStream(u, ua, "https://www.youtube.com/", "${cName.take(8)}-m4a"))
                                break
                            }
                        }
                    }
                }
            }
            if (results.size >= 3) break
        }

        if (results.isEmpty()) {
            runCatching {
                val payload = JSONObject().apply {
                    put("videoId", videoId)
                    put("contentCheckOk", true)
                    put("racyCheckOk", true)
                    put("context", JSONObject().apply {
                        put("client", JSONObject().apply {
                            put("clientName", "ANDROID_VR")
                            put("clientVersion", "1.60.19")
                            put("deviceMake", "Oculus")
                            put("deviceModel", "Quest 3")
                            put("osName", "Android")
                            put("osVersion", "12L")
                            put("androidSdkVersion", 32)
                            put("hl", "vi")
                            put("gl", "VN")
                        })
                    })
                }
                val req = Request.Builder()
                    .url("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
                    .header("User-Agent", uaVr)
                    .header("X-YouTube-Client-Name", "28")
                    .header("X-YouTube-Client-Version", "1.60.19")
                    .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val sd = JSONObject(resp.body?.string().orEmpty()).optJSONObject("streamingData") ?: return@use
                    val adaptive = sd.optJSONArray("adaptiveFormats")
                    if (adaptive != null) {
                        for (i in 0 until adaptive.length()) {
                            val f = adaptive.optJSONObject(i) ?: continue
                            val mime = f.optString("mimeType").lowercase(Locale.ROOT)
                            val u = f.optString("url").trim()
                            if (u.isNotBlank() && mime.startsWith("audio/mp4")) {
                                results.add(ResolvedStream(u, uaVr, "", "VR-m4a"))
                                break
                            }
                        }
                    }
                }
            }
        }
        return results
    }
}
