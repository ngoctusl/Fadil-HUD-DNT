package com.fadil.obdhud.assistant

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import androidx.annotation.RequiresApi
import kotlin.math.sqrt

/**
 * Bộ thu âm thanh tham chiếu (Far-End Reference) trực tiếp từ luồng nhạc hệ thống Android 10+
 * thông qua MediaProjection + AudioPlaybackCaptureConfiguration (16kHz Mono PCM 16-bit).
 *
 * Dùng làm kênh tham chiếu thứ 2 cho bộ Khử tiếng vọng / Khử nhạc 2 kênh (TwoChannelMusicAecEngine):
 * - Lưu bộ đệm vòng 1.0 giây (16.000 mẫu) để bộ AEC tự căn chỉnh độ trễ của app EQ/DSP + loa cabin (0..300ms).
 * - Tự phát hiện khi app nhạc chặn allowAudioPlaybackCapture (trả toàn số 0) để AEC bỏ qua an toàn.
 */
@RequiresApi(Build.VERSION_CODES.Q)
class SystemAudioRefCapturer(
    private val mediaProjection: MediaProjection,
    private val onStoppedExternally: () -> Unit = {}
) {
    companion object {
        const val SAMPLE_RATE = 16_000
        private const val CHUNK_SAMPLES = 512
        // Bộ đệm vòng 1.0 giây (16.384 mẫu = lũy thừa của 2 để truy cập bitmask cực nhanh)
        private const val RING_SIZE = 16_384
        private const val RING_MASK = RING_SIZE - 1
    }

    private val ringLock = Any()
    private val ringBuf = ShortArray(RING_SIZE)
    private var ringWritePos: Long = 0L

    @Volatile private var running = false
    @Volatile private var lastRefRms: Float = 0f
    @Volatile private var lastNonZeroAudioMs: Long = 0L
    @Volatile private var lastReadTimestampMs: Long = 0L
    private var captureThread: Thread? = null
    private var audioRecord: AudioRecord? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stop(notifyExternal = true)
        }
    }

    val isActive: Boolean
        get() = running

    val currentRefRms: Float
        get() = lastRefRms

    /**
     * Trả về true nếu luồng nhạc số hệ thống thực sự đang phát có biên độ (không bị app chặn trả về 0).
     */
    fun isDigitalMusicAudible(windowMs: Long = 1_200L): Boolean {
        if (!running) return false
        val now = System.currentTimeMillis()
        if (now - lastReadTimestampMs > 1_500L) return false
        return lastRefRms >= 10f || (now - lastNonZeroAudioMs) in 0L..windowMs
    }

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (running) return true
        return try {
            mediaProjection.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))

            val config = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .excludeUid(Process.myUid())
                .build()

            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build()

            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(CHUNK_SAMPLES * 4)

            val rec = AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(minBuf * 2)
                .setAudioPlaybackCaptureConfig(config)
                .build()

            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { rec.release() }
                runCatching { mediaProjection.unregisterCallback(projectionCallback) }
                return false
            }

            audioRecord = rec
            synchronized(ringLock) {
                ringBuf.fill(0)
                ringWritePos = 0L
            }
            running = true
            rec.startRecording()

            val t = Thread({
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
                val localBuf = ShortArray(CHUNK_SAMPLES)
                while (running) {
                    val r = try {
                        rec.read(localBuf, 0, localBuf.size)
                    } catch (_: Throwable) {
                        -1
                    }
                    if (r < 0) {
                        break
                    }
                    if (r == 0) {
                        try { Thread.sleep(10L) } catch (_: InterruptedException) { break }
                        continue
                    }
                    var sumSq = 0.0
                    synchronized(ringLock) {
                        var wp = ringWritePos
                        for (i in 0 until r) {
                            val s = localBuf[i]
                            ringBuf[(wp and RING_MASK.toLong()).toInt()] = s
                            wp++
                            sumSq += s.toDouble() * s.toDouble()
                        }
                        ringWritePos = wp
                    }
                    val rms = sqrt(sumSq / r).toFloat()
                    lastRefRms = rms
                    val now = System.currentTimeMillis()
                    lastReadTimestampMs = now
                    if (rms >= 10f) {
                        lastNonZeroAudioMs = now
                    }
                }
            }, "Fadil-AudioRef-Capture").apply { isDaemon = true }
            captureThread = t
            t.start()
            true
        } catch (_: Throwable) {
            stop(notifyExternal = false)
            false
        }
    }

    /**
     * Đọc chính xác [count] mẫu tham chiếu tại độ trễ [delaySamples] mẫu tính ngược từ thời điểm mới nhất.
     * Trả về false nếu bộ đệm chưa đủ mẫu hoặc bộ thu đã dừng.
     */
    fun readDelayedFrame(dest: ShortArray, count: Int, delaySamples: Int): Boolean {
        if (!running || count <= 0 || count > dest.size) return false
        val safeDelay = delaySamples.coerceIn(0, RING_SIZE - count - 64)
        synchronized(ringLock) {
            val needed = count.toLong() + safeDelay.toLong()
            if (ringWritePos < needed) return false
            val startPos = ringWritePos - needed
            for (i in 0 until count) {
                dest[i] = ringBuf[((startPos + i) and RING_MASK.toLong()).toInt()]
            }
        }
        return true
    }

    /**
     * Đọc cửa sổ lịch sử [count] mẫu gần nhất (dùng cho bộ ước lượng độ trễ chéo EQ/DSP + cabin).
     */
    fun readRecentHistory(dest: ShortArray, count: Int): Boolean {
        if (!running || count <= 0 || count > dest.size || count >= RING_SIZE) return false
        synchronized(ringLock) {
            if (ringWritePos < count.toLong()) return false
            val startPos = ringWritePos - count.toLong()
            for (i in 0 until count) {
                dest[i] = ringBuf[((startPos + i) and RING_MASK.toLong()).toInt()]
            }
        }
        return true
    }

    fun stop(notifyExternal: Boolean = false) {
        val wasRunning = running
        running = false
        val t = captureThread
        captureThread = null
        runCatching { t?.interrupt() }
        val rec = audioRecord
        audioRecord = null
        if (rec != null) {
            runCatching { if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) rec.stop() }
            runCatching { rec.release() }
        }
        runCatching { mediaProjection.unregisterCallback(projectionCallback) }
        runCatching { mediaProjection.stop() }
        lastRefRms = 0f
        if (notifyExternal && wasRunning) {
            onStoppedExternally()
        }
    }
}
