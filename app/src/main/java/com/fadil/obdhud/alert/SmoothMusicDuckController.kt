package com.fadil.obdhud.alert

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import com.fadil.obdhud.data.PrefsManager
import com.fadil.obdhud.overlay.EdgeLedOverlayController
import com.fadil.obdhud.service.ObdForegroundService
import com.fadil.obdhud.service.OxproNotificationListenerService
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Bộ giảm âm lượng nhạc phản xạ nhanh & êm ái (Fast-Attack / Smooth-Release Music Ducking)
 * khi micro phát hiện chủ xe chớm cất tiếng hoặc đang nói:
 * - Fast-Attack (~90-140ms): hạ theo bước tỉ lệ (~45% khoảng cách còn lại mỗi 24ms) để nhạc tụt nhanh
 *   xuống đúng mức % người dùng chọn ngay từ âm tiết đầu tiên -> micro bắt giọng cực nhạy, không bị giật cục.
 * - Pre-Speech Early Onset: hỗ trợ hạ nhạc sớm khi mic mới chớm nghe giọng người; nếu chỉ là tiếng đệm ngắn
 *   không thành câu thì tự nhả êm sau 750ms.
 * - Smooth-Release: sau khi dứt câu (và TTS nói xong), chờ 1.1s rồi nâng dần từng nấc mỗi 105ms về mức gốc.
 * - Tự nhường quyền ngay nếu tài xế tự vặn núm/phím vô-lăng chỉnh âm lượng thủ công.
 */
class SmoothMusicDuckController(
    private val context: Context,
    private val prefs: PrefsManager
) {
    companion object {
        private const val FADE_DOWN_STEP_MS = 24L
        private const val FADE_UP_STEP_MS = 105L
        private const val RELEASE_HOLD_MS = 1_100L
        private const val EARLY_ONSET_HOLD_MS = 750L

        @Volatile
        private var activeInstance: SmoothMusicDuckController? = null

        @Volatile
        var savedOriginalVolume: Int = -1
            private set

        @Volatile
        var isCurrentlyDucked: Boolean = false
            private set

        fun onTtsFinished() {
            activeInstance?.handleTtsFinished()
        }
    }

    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var voiceActiveNow: Boolean = false
    private var targetDuckedVolume: Int = -1
    private var lastAppliedVolume: Int = -1
    private var isFadingDown: Boolean = false
    private var isFadingUp: Boolean = false

    init {
        activeInstance = this
    }

    private val fadeDownRunnable = object : Runnable {
        override fun run() {
            val am = audioManager ?: return
            if (!isFadingDown || savedOriginalVolume < 0 || targetDuckedVolume < 0) return
            val cur = runCatching { am.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(-1)
            if (cur < 0) {
                resetState()
                return
            }
            // Nếu tài xế vừa tự vặn núm chỉnh âm lượng tăng lên hoặc lệch >= 3 nấc so với bước vừa đặt -> tôn trọng ngay
            if (lastAppliedVolume >= 0 && abs(cur - lastAppliedVolume) >= 3) {
                resetState()
                return
            }
            if (cur <= targetDuckedVolume) {
                isFadingDown = false
                lastAppliedVolume = cur
                return
            }
            // Hạ nhanh theo tỉ lệ (~45% khoảng còn lại mỗi 24ms) -> dù đầu xe 15 hay 30 nấc vẫn tụt êm trong ~100ms!
            val remaining = cur - targetDuckedVolume
            val step = ceil(remaining * 0.45f).toInt().coerceAtLeast(1)
            val next = (cur - step).coerceAtLeast(targetDuckedVolume)
            runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0) }
            lastAppliedVolume = next
            if (next > targetDuckedVolume) {
                mainHandler.postDelayed(this, FADE_DOWN_STEP_MS)
            } else {
                isFadingDown = false
            }
        }
    }

    private val startFadeUpRunnable = Runnable {
        if (voiceActiveNow || TtsAlertEngine.isAnyTtsSpeaking) return@Runnable
        if (!isCurrentlyDucked || savedOriginalVolume < 0) return@Runnable
        isFadingDown = false
        mainHandler.removeCallbacks(fadeDownRunnable)
        isFadingUp = true
        mainHandler.post(fadeUpRunnable)
    }

    private val fadeUpRunnable = object : Runnable {
        override fun run() {
            val am = audioManager ?: return
            if (!isFadingUp || savedOriginalVolume < 0) return
            if (voiceActiveNow || TtsAlertEngine.isAnyTtsSpeaking) {
                isFadingUp = false
                return
            }
            val cur = runCatching { am.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(-1)
            if (cur < 0) {
                resetState()
                return
            }
            // Nếu tài xế tự vặn âm lượng trong lúc đang khôi phục -> dừng ngay, tôn trọng tài xế
            if (lastAppliedVolume >= 0 && abs(cur - lastAppliedVolume) >= 2) {
                resetState()
                return
            }
            if (cur >= savedOriginalVolume) {
                resetState()
                return
            }
            val maxVol = runCatching { am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(15)
            val step = if (maxVol >= 24 && (savedOriginalVolume - cur) >= 4) 2 else 1
            val next = (cur + step).coerceAtMost(savedOriginalVolume)
            runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0) }
            lastAppliedVolume = next
            if (next < savedOriginalVolume) {
                mainHandler.postDelayed(this, FADE_UP_STEP_MS)
            } else {
                resetState()
            }
        }
    }

    /**
     * Gọi ngay khi micro mới CHỚM phát hiện chủ xe bắt đầu cất tiếng (frame 1-2) lúc nhạc đang phát:
     * Hạ nhạc xuống thật nhanh (~100ms) để micro bắt trọn câu nhạy nhất; nếu sau 750ms không vào trạng thái
     * LISTENING thực sự thì tự nâng nhạc lại êm ái.
     */
    fun onEarlyVoiceOnset() {
        mainHandler.post {
            if (!prefs.voiceDuckMusicEnabled) return@post
            val ducked = triggerFastDuckLocked()
            if (ducked && !voiceActiveNow && !TtsAlertEngine.isAnyTtsSpeaking) {
                mainHandler.removeCallbacks(startFadeUpRunnable)
                mainHandler.postDelayed(startFadeUpRunnable, EARLY_ONSET_HOLD_MS)
            }
        }
    }

    /**
     * Bấm phím giọng nói trên vô-lăng (Push-to-Talk) hoặc chạm nút mic HUD:
     * Hạ nhạc TỨC THÌ xuống tối đa 12% (hoặc mức người dùng chọn nếu thấp hơn) bất kể độ to loa,
     * tạo khoảng lặng tuyệt đối cho micro bắt câu lệnh ngay lập tức!
     */
    fun onForcePushToTalkDuck() {
        mainHandler.post {
            voiceActiveNow = true
            mainHandler.removeCallbacks(startFadeUpRunnable)
            mainHandler.removeCallbacks(fadeUpRunnable)
            isFadingUp = false
            val am = audioManager ?: return@post
            val cur = runCatching { am.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(0)
            if (!isCurrentlyDucked || savedOriginalVolume < 0) {
                if (cur <= 1) return@post
                savedOriginalVolume = cur
                lastAppliedVolume = cur
            }
            val baseVol = savedOriginalVolume
            val userPct = prefs.voiceDuckMusicPercent.coerceIn(0, 100)
            val pttPct = minOf(userPct, 12)
            val target = if (pttPct == 0) 0 else (baseVol * pttPct / 100f).roundToInt().coerceIn(1, baseVol)
            targetDuckedVolume = target
            isCurrentlyDucked = true
            if (cur > target) {
                isFadingDown = true
                mainHandler.removeCallbacks(fadeDownRunnable)
                fadeDownRunnable.run()
            }
        }
    }

    fun onHumanVoiceDetected() {
        mainHandler.post {
            voiceActiveNow = true
            mainHandler.removeCallbacks(startFadeUpRunnable)
            mainHandler.removeCallbacks(fadeUpRunnable)
            isFadingUp = false
            triggerFastDuckLocked()
        }
    }

    private fun triggerFastDuckLocked(): Boolean {
        if (!prefs.voiceDuckMusicEnabled) return false
        val pct = prefs.voiceDuckMusicPercent.coerceIn(0, 100)
        if (pct >= 100) return false
        val am = audioManager ?: return false

        // Chỉ hạ nhạc khi thực sự đang có nhạc phát (tránh đụng âm lượng lúc xe yên tĩnh)
        val musicActive = runCatching { am.isMusicActive }.getOrDefault(false) ||
            OxproNotificationListenerService.isAnyMediaPlayingNow(context) ||
            EdgeLedOverlayController.isDirectDigitalAudioActive(1_500L) ||
            ObdForegroundService.isMusicAecCaptureActive
        if (!musicActive && !isCurrentlyDucked) return false

        val cur = runCatching { am.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(0)
        if (!isCurrentlyDucked || savedOriginalVolume < 0) {
            if (cur <= 1 && pct > 0) return false
            savedOriginalVolume = cur
            lastAppliedVolume = cur
        }
        val baseVol = savedOriginalVolume
        val target = if (pct == 0) 0 else (baseVol * pct / 100f).roundToInt().coerceIn(1, baseVol)
        if (target >= baseVol) {
            if (!isCurrentlyDucked) resetState()
            return false
        }

        targetDuckedVolume = target
        isCurrentlyDucked = true
        if (cur > target) {
            isFadingUp = false
            mainHandler.removeCallbacks(fadeUpRunnable)
            if (!isFadingDown) {
                isFadingDown = true
                mainHandler.removeCallbacks(fadeDownRunnable)
                // Thực thi bước hạ đầu tiên NGAY LẬP TỨC (0ms trễ) để tạo khoảng tĩnh cho micro bắt giọng nhạy!
                fadeDownRunnable.run()
            }
        }
        return true
    }

    fun onHumanVoiceEnded() {
        mainHandler.post {
            voiceActiveNow = false
            if (!isCurrentlyDucked || savedOriginalVolume < 0) return@post
            mainHandler.removeCallbacks(startFadeUpRunnable)
            if (!TtsAlertEngine.isAnyTtsSpeaking) {
                mainHandler.postDelayed(startFadeUpRunnable, RELEASE_HOLD_MS)
            }
        }
    }

    private fun handleTtsFinished() {
        mainHandler.post {
            if (!voiceActiveNow && isCurrentlyDucked && savedOriginalVolume >= 0) {
                mainHandler.removeCallbacks(startFadeUpRunnable)
                mainHandler.postDelayed(startFadeUpRunnable, 450L)
            }
        }
    }

    fun restoreImmediately() {
        mainHandler.removeCallbacksAndMessages(null)
        val am = audioManager
        val orig = savedOriginalVolume
        if (am != null && isCurrentlyDucked && orig >= 0) {
            runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, orig, 0) }
        }
        resetState()
        if (activeInstance === this) activeInstance = null
    }

    private fun resetState() {
        mainHandler.removeCallbacks(fadeDownRunnable)
        mainHandler.removeCallbacks(startFadeUpRunnable)
        mainHandler.removeCallbacks(fadeUpRunnable)
        isFadingDown = false
        isFadingUp = false
        isCurrentlyDucked = false
        savedOriginalVolume = -1
        targetDuckedVolume = -1
        lastAppliedVolume = -1
    }
}
