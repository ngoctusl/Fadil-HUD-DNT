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
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * TRÌNH PHÁT ZING MP3 ẨN DƯỚI NỀN ĐỘC LẬP (LƯU RIÊNG CHO CÔNG TẮC CÀI ĐẶT).
 * Tách hoàn toàn khỏi HiddenMusicPlayer (Lab Test) để mọi thử nghiệm Cách 1..6 trong Lab Test
 * KHÔNG BAO GIỜ làm hỏng bản chạy ổn định đang lưu trong Cài đặt.
 *
 * Lõi phát: Zing MP3 (Zing-128) -> YouTube InnerTube VISIONOS (client 101 v1.02, không cần PO Token/JS)
 * với đầy đủ User-Agent + Origin + Referer (Cách 7: Vừa phát vừa Cache cục bộ 256KB→512KB + Retry 5x và HLS .m3u8).
 */
object FrozenZingHiddenPlayer {

    data class TrackItem(
        val id: String,
        val title: String,
        val artist: String,
        val sourceType: String,
        val zingCode: String = ""
    )

    private data class ResolvedStream(
        val url: String,
        val userAgent: String,
        val referer: String,
        val origin: String,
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
    private const val UA_VISIONOS = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15"

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { change ->
        val mp = mediaPlayer ?: return@OnAudioFocusChangeListener
        runCatching {
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> mp.setVolume(0.30f, 0.30f)
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> mp.setVolume(0.25f, 0.25f)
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

    private class FrozenRangeDataSource(
        private val url: String,
        private val userAgent: String,
        private val referer: String,
        private val origin: String,
        private val totalSize: Long
    ) : MediaDataSource() {

        private val chunkSize = 524_288
        private var cacheStart: Long = -1L
        private var cacheData: ByteArray = ByteArray(0)
        @Volatile private var closed = false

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

            val endPos = if (totalSize > 0L) minOf(position + chunkSize - 1L, totalSize - 1L) else position + chunkSize - 1L
            for (attempt in 0 until 5) {
                if (closed) return -1
                val rb = Request.Builder()
                    .url(url)
                    .header("User-Agent", userAgent)
                    .header("Range", "bytes=$position-$endPos")
                if (referer.isNotBlank()) rb.header("Referer", referer)
                if (origin.isNotBlank()) rb.header("Origin", origin)
                val bytes = runCatching {
                    SharedHttpClient.withTimeouts(6_000L, 10_000L).newCall(rb.get().build()).execute().use { resp ->
                        if (!resp.isSuccessful && resp.code != 206) return@use null
                        val raw = resp.body?.bytes() ?: return@use null
                        if (resp.code == 200 && position > 0L) {
                            if (position >= raw.size) return@use ByteArray(0)
                            raw.copyOfRange(position.toInt(), raw.size)
                        } else raw
                    }
                }.getOrNull()
                if (bytes != null && bytes.isNotEmpty()) {
                    cacheStart = position
                    cacheData = bytes
                    val avail = minOf(maxToRead, bytes.size)
                    System.arraycopy(bytes, 0, buffer, offset, avail)
                    return avail
                }
                if (attempt + 1 < 5) runCatching { Thread.sleep(250L * (attempt + 1)) }
            }
            return -1
        }

        override fun close() {
            closed = true
            cacheData = ByteArray(0)
            cacheStart = -1L
        }
    }

    fun isActiveOrPlaying(): Boolean {
        return mediaPlayer != null && isPrepared && !isPausedByUser
    }

    @Volatile var isAutoContextSession: Boolean = false
        private set

    fun setAutoContextSessionFlag(isAuto: Boolean) {
        isAutoContextSession = isAuto
    }

    fun hasActiveSession(): Boolean = mediaPlayer != null && currentTrack != null

    fun getCurrentTrackSummary(): String? {
        val t = currentTrack ?: return null
        return if (t.artist.isNotBlank()) "${t.title} - ${t.artist}" else t.title
    }

    fun handleMediaKey(keyCode: Int): Boolean {
        if (!hasActiveSession()) return false
        return when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP -> { pause(); true }
            KeyEvent.KEYCODE_MEDIA_PLAY -> { resume(); true }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { if (isActiveOrPlaying()) pause() else resume(); true }
            KeyEvent.KEYCODE_MEDIA_NEXT -> { skipNext(); true }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { skipPrevious(); true }
            else -> false
        }
    }

    fun pause() {
        isPausedByUser = true
        isAutoContextSession = false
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
        isAutoContextSession = false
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
        ioExecutor.execute { resolveAndPlayTrack(ctx, nextTrack, gen, onLog, allowAdvanceOnFail = true) }
    }

    fun skipPrevious(onLog: ((String) -> Unit)? = null) {
        val ctx = appContext ?: return
        val prevTrack = synchronized(queueLock) {
            if (queue.isEmpty()) return
            queueIndex = if (queueIndex <= 0) queue.lastIndex else queueIndex - 1
            queue[queueIndex]
        }
        val gen = requestGen.incrementAndGet()
        ioExecutor.execute { resolveAndPlayTrack(ctx, prevTrack, gen, onLog, allowAdvanceOnFail = false) }
    }

    fun playQueryHidden(context: Context, query: String, onLog: ((String) -> Unit)? = null) {
        val ctx = context.applicationContext
        appContext = ctx
        ensureMediaSession(ctx)

        val cleanQ = query.trim().ifBlank { "nhạc trẻ Việt Nam hay nhất" }
        val gen = requestGen.incrementAndGet()
        isPausedByUser = false
        consecutiveErrors = 0
        onLog?.invoke("🔒 [Bản lưu riêng Cài đặt] Đang tìm nhạc ẩn cho '$cleanQ'...")

        ioExecutor.execute {
            val zingTracks = runCatching { searchZingTracks(cleanQ) }.getOrDefault(emptyList())
            if (gen != requestGen.get()) return@execute

            if (zingTracks.isNotEmpty()) {
                for (zIdx in zingTracks.indices.take(3)) {
                    if (gen != requestGen.get()) return@execute
                    val candZ = zingTracks[zIdx]
                    val zStream = runCatching { resolveZingDirectAudioUrl(candZ) }.getOrNull()
                    if (gen != requestGen.get()) return@execute
                    if (zStream != null) {
                        val verified = verifyStream(zStream)
                        if (verified != null) {
                            synchronized(queueLock) {
                                queue.clear()
                                queue.addAll(zingTracks)
                                queueIndex = zIdx
                            }
                            startStreaming(ctx, candZ, verified, gen, onLog)
                            return@execute
                        }
                    }
                }
            }

            val ytQuery = zingTracks.firstOrNull()?.let {
                if (it.artist.isNotBlank()) "${it.title} ${it.artist}" else it.title
            } ?: cleanQ
            val ytTracks = runCatching { searchYouTubeAudioTracks(ytQuery) }.getOrDefault(emptyList())
            if (gen != requestGen.get() || ytTracks.isEmpty()) return@execute

            synchronized(queueLock) {
                queue.clear()
                queue.addAll(ytTracks)
                queueIndex = 0
            }

            for (idx in ytTracks.indices.take(4)) {
                if (gen != requestGen.get()) return@execute
                val cand = ytTracks[idx]
                val candidates = runCatching { resolveVisionOsStreams(cand.id, onLog) }.getOrDefault(emptyList())
                for (s in candidates) {
                    if (gen != requestGen.get()) return@execute
                    val verified = verifyStream(s)
                    if (verified != null) {
                        synchronized(queueLock) { queueIndex = idx }
                        startStreaming(ctx, cand, verified, gen, onLog)
                        return@execute
                    }
                }
            }
            onLog?.invoke("❌ [Bản lưu riêng] Không lấy được luồng audio hợp lệ cho '$cleanQ'.")
        }
    }

    private fun resolveAndPlayTrack(ctx: Context, track: TrackItem, gen: Int, onLog: ((String) -> Unit)?, allowAdvanceOnFail: Boolean) {
        if (gen != requestGen.get()) return
        val candidates = mutableListOf<ResolvedStream>()
        if (track.sourceType == "ZING") {
            runCatching { resolveZingDirectAudioUrl(track) }.getOrNull()?.let { candidates.add(it) }
            if (candidates.isEmpty()) {
                val q = if (track.artist.isNotBlank()) "${track.title} ${track.artist}" else track.title
                val yt = runCatching { searchYouTubeAudioTracks(q).firstOrNull() }.getOrNull()
                if (yt != null) candidates.addAll(runCatching { resolveVisionOsStreams(yt.id) }.getOrDefault(emptyList()))
            }
        } else {
            candidates.addAll(runCatching { resolveVisionOsStreams(track.id) }.getOrDefault(emptyList()))
        }
        for (s in candidates) {
            if (gen != requestGen.get()) return
            val verified = verifyStream(s)
            if (verified != null) {
                startStreaming(ctx, track, verified, gen, onLog)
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
                resolveAndPlayTrack(ctx, next, gen, onLog, allowAdvanceOnFail = false)
            }
        }
    }

    private fun verifyStream(stream: ResolvedStream): ResolvedStream? {
        return runCatching {
            val rb = Request.Builder()
                .url(stream.url)
                .header("User-Agent", stream.userAgent)
            if (stream.referer.isNotBlank()) rb.header("Referer", stream.referer)
            if (stream.origin.isNotBlank()) rb.header("Origin", stream.origin)
            if (!stream.isHls) rb.header("Range", "bytes=0-65535")
            SharedHttpClient.withTimeouts(5_000L, 6_000L).newCall(rb.get().build()).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 206) return@use null
                if (stream.isHls) {
                    val head = resp.body?.string().orEmpty().take(256)
                    if (!head.contains("#EXTM3U")) return@use null
                    return@use stream.copy(contentLength = -1L, isHls = true)
                }
                val cr = resp.header("Content-Range").orEmpty()
                val total = if (cr.contains("/")) cr.substringAfter("/").trim().toLongOrNull() ?: -1L
                else if (resp.code == 206) -1L
                else resp.header("Content-Length")?.toLongOrNull() ?: -1L
                stream.copy(contentLength = total)
            }
        }.getOrNull()
    }

    private fun startStreaming(ctx: Context, track: TrackItem, stream: ResolvedStream, gen: Int, onLog: ((String) -> Unit)?) {
        mainHandler.post {
            if (gen != requestGen.get()) return@post
            cancelPrepareWatchdog()
            releasePlayerOnly()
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
                if (!stream.isHls && stream.contentLength > 0L) {
                    val musicDir = File(ctx.cacheDir, "hidden_music").apply { mkdirs() }
                    runCatching { musicDir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(2)?.forEach { it.delete() } }
                    val ext = if (stream.tag.contains("128")) "mp3" else "m4a"
                    val progFile = File(musicDir, "frozen_prog_${gen}_${System.currentTimeMillis()}.$ext")
                    mp.setDataSource(ProgressiveCacheMediaDataSource(progFile, stream.url, stream.userAgent, stream.referer, stream.origin, stream.contentLength, stream.tag, onLog))
                } else {
                    val headers = HashMap<String, String>().apply {
                        put("User-Agent", stream.userAgent)
                        if (stream.referer.isNotBlank()) put("Referer", stream.referer)
                        if (stream.origin.isNotBlank()) put("Origin", stream.origin)
                    }
                    mp.setDataSource(ctx, Uri.parse(stream.url), headers)
                }
                val watchdog = Runnable {
                    if (gen != requestGen.get() || mediaPlayer !== mp || isPrepared) return@Runnable
                    consecutiveErrors++
                    if (consecutiveErrors <= 2) skipNext(onLog) else {
                        releasePlayerOnly()
                        updateSessionState(PlaybackState.STATE_ERROR)
                    }
                }
                prepareWatchdogRunnable = watchdog
                mainHandler.postDelayed(watchdog, 7_500L)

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
                        onLog?.invoke("✅ [Bản lưu riêng | ${stream.tag}] ĐANG PHÁT ẨN: '${track.title}'")
                    }
                }
                mp.setOnCompletionListener {
                    if (gen != requestGen.get()) return@setOnCompletionListener
                    cancelPrepareWatchdog()
                    skipNext(onLog)
                }
                mp.setOnErrorListener { _, _, _ ->
                    if (gen != requestGen.get()) return@setOnErrorListener true
                    cancelPrepareWatchdog()
                    isPrepared = false
                    consecutiveErrors++
                    if (consecutiveErrors <= 2) skipNext(onLog) else updateSessionState(PlaybackState.STATE_ERROR)
                    true
                }
                mp.prepareAsync()
            }.onFailure {
                cancelPrepareWatchdog()
                releasePlayerOnly()
                updateSessionState(PlaybackState.STATE_ERROR)
            }
        }
    }

    private fun cancelPrepareWatchdog() {
        prepareWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        prepareWatchdogRunnable = null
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
                val ms = MediaSession(ctx, "FadilFrozenZingMusic")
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
            ms.setMetadata(
                MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, track.title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, track.artist.ifBlank { "Fadil HUD Music" })
                    .build()
            )
        }
    }

    private fun updateSessionState(state: Int) {
        val ms = mediaSession ?: return
        runCatching {
            val actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP or
                PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS
            val pos = runCatching { if (isPrepared) (mediaPlayer?.currentPosition?.toLong() ?: 0L) else 0L }.getOrDefault(0L)
            ms.setPlaybackState(
                PlaybackState.Builder()
                    .setActions(actions)
                    .setState(state, pos, if (state == PlaybackState.STATE_PLAYING) 1.0f else 0.0f)
                    .build()
            )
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
            .get().build()
        val out = mutableListOf<TrackItem>()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val dataArr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("data") ?: return emptyList()
            for (i in 0 until dataArr.length()) {
                val songs = dataArr.optJSONObject(i)?.optJSONArray("song") ?: continue
                for (k in 0 until songs.length()) {
                    val s = songs.optJSONObject(k) ?: continue
                    val id = s.optString("id").trim()
                    if (id.isBlank()) continue
                    out.add(TrackItem(id, s.optString("name").trim().ifBlank { query }, s.optString("artist").trim(), "ZING"))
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
            .get().build()
        var code = track.zingCode
        runCatching {
            client.newCall(infoReq).execute().use { resp ->
                if (resp.isSuccessful) {
                    val data = JSONObject(resp.body?.string().orEmpty()).optJSONObject("data")
                    val directSrc = data?.optJSONObject("source")?.optString("128").orEmpty().trim()
                    if (directSrc.length > 10 && directSrc != "VIP") {
                        val u = if (directSrc.startsWith("//")) "https:$directSrc" else directSrc
                        return ResolvedStream(u, UA_CHROME, "https://zingmp3.vn/", "https://zingmp3.vn", "Zing-128")
                    }
                    if (code.isBlank()) code = data?.optString("code").orEmpty().trim()
                }
            }
        }
        if (code.isBlank()) return null
        val srcReq = Request.Builder()
            .url("https://mp3.zing.vn/xhr/media/get-source?type=audio&key=$code")
            .header("User-Agent", UA_CHROME)
            .header("Referer", "https://mp3.zing.vn/")
            .get().build()
        client.newCall(srcReq).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val src = JSONObject(resp.body?.string().orEmpty()).optJSONObject("data")?.optJSONObject("source")?.optString("128").orEmpty().trim()
            if (src.length > 10 && src != "VIP") {
                val u = if (src.startsWith("//")) "https:$src" else src
                return ResolvedStream(u, UA_CHROME, "https://zingmp3.vn/", "https://zingmp3.vn", "Zing-128")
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
                    put("clientVersion", "2.20260708.00.00")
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
                val title = m.groupValues[2].replace("\\u0026", "&").replace("\\\"", "\"").trim()
                out.add(TrackItem(vid, title, "Audio Ngầm", "YT"))
                if (out.size >= 8) break
            }
            if (out.isEmpty()) {
                for (m in Regex(""""videoId":"([A-Za-z0-9_-]{11})"""").findAll(raw)) {
                    val vid = m.groupValues[1]
                    if (!seen.add(vid)) continue
                    out.add(TrackItem(vid, query, "Audio Ngầm", "YT"))
                    if (out.size >= 6) break
                }
            }
        }
        return out
    }

    private fun resolveVisionOsStreams(videoId: String, onLog: ((String) -> Unit)? = null): List<ResolvedStream> {
        val client = SharedHttpClient.withTimeouts(5_000L, 6_000L)
        val vd = fetchFreshVisitorData(UA_VISIONOS)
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
                        put("userAgent", UA_VISIONOS)
                        if (vd.isNotBlank()) put("visitorData", vd)
                        put("hl", "vi")
                        put("gl", "VN")
                    })
                })
            }
            val rb = Request.Builder()
                .url("https://youtubei.googleapis.com/youtubei/v1/player?prettyPrint=false")
                .header("User-Agent", UA_VISIONOS)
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
                val adaptive = sd.optJSONArray("adaptiveFormats")
                if (adaptive != null) {
                    for (i in 0 until adaptive.length()) {
                        val f = adaptive.optJSONObject(i) ?: continue
                        val mime = f.optString("mimeType").lowercase(Locale.ROOT)
                        val u = f.optString("url").trim()
                        if (u.isNotBlank() && mime.startsWith("audio/mp4")) {
                            results.add(ResolvedStream(u, UA_VISIONOS, "https://www.youtube.com/", "https://www.youtube.com", "VISIONOS-m4a"))
                            break
                        }
                    }
                }
                val hls = sd.optString("hlsManifestUrl").trim()
                if (hls.startsWith("http")) {
                    results.add(ResolvedStream(hls, UA_VISIONOS, "https://www.youtube.com/", "https://www.youtube.com", "VISIONOS-hls", isHls = true))
                }
                val formats = sd.optJSONArray("formats")
                if (formats != null) {
                    for (i in 0 until formats.length()) {
                        val f = formats.optJSONObject(i) ?: continue
                        val mime = f.optString("mimeType").lowercase(Locale.ROOT)
                        val u = f.optString("url").trim()
                        if (u.isNotBlank() && mime.contains("mp4")) {
                            results.add(ResolvedStream(u, UA_VISIONOS, "https://www.youtube.com/", "https://www.youtube.com", "VISIONOS-mp4"))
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
}
