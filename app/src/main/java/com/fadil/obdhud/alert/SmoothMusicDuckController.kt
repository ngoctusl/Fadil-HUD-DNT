package com.fadil.obdhud.alert

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import com.fadil.obdhud.data.PrefsManager
import com.fadil.obdhud.overlay.EdgeLedOverlayController
import com.fadil.obdhud.service.OxproNotificationListenerService
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Bộ giảm âm lượng nhạc êm ái theo từng nấc (Smooth Music Fade-Down / Fade-Up) khi micro phát hiện người nói:
 * - Hạ nhỏ từng nấc mỗi 65ms xuống đúng mức % người dùng chọn -> dễ chịu, không bị giật cục đột ngột.
 * - Giữ êm trong lúc người dùng đang nói, lúc AI đang giải mã và lúc trợ lý đang trả lời (TTS).
 * - Chờ thêm 1.1 giây sau khi dứt câu rồi mới nâng dần từng nấc mỗi 110ms trở về âm lượng gốc ban đầu.
 * - Tự nhường quyền nếu người lái tự vặn núm/phím vô-lăng chỉnh âm lượng thủ công trong lúc đang hạ nhạc.
 */
class SmoothMusicDuckController(
    private val context: Context,
    private val prefs: PrefsManager
) {
    companion object {
        private const val FADE_DOWN_STEP_MS = 65L
        private const val FADE_UP_STEP_MS = 110L
        private const val RELEASE_HOLD_MS = 1_100L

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
            // Nếu tài xế vừa tự vặn núm chỉnh âm lượng lệch >= 2 nấc -> tôn trọng ngay, không ép lại
            if (lastAppliedVolume >= 0 && abs(cur - lastAppliedVolume) >= 2) {
                resetState()
                return
            }
            if (cur <= targetDuckedVolume) {
                isFadingDown = false
                lastAppliedVolume = cur
                return
            }
            val next = (cur - 1).coerceAtLeast(targetDuckedVolume)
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
            val next = (cur + 1).coerceAtMost(savedOriginalVolume)
            runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0) }
            lastAppliedVolume = next
            if (next < savedOriginalVolume) {
                mainHandler.postDelayed(this, FADE_UP_STEP_MS)
            } else {
                resetState()
            }
        }
    }

    fun onHumanVoiceDetected() {
        mainHandler.post {
            voiceActiveNow = true
            mainHandler.removeCallbacks(startFadeUpRunnable)
            mainHandler.removeCallbacks(fadeUpRunnable)
            isFadingUp = false

            if (!prefs.voiceDuckMusicEnabled) return@post
            val pct = prefs.voiceDuckMusicPercent.coerceIn(0, 100)
            if (pct >= 100) return@post
            val am = audioManager ?: return@post

            // Chỉ hạ nhạc khi thực sự đang có nhạc phát (tránh đụng âm lượng lúc xe yên tĩnh)
            val musicActive = runCatching { am.isMusicActive }.getOrDefault(false) ||
                OxproNotificationListenerService.isAnyMediaPlayingNow(context) ||
                EdgeLedOverlayController.isDirectDigitalAudioActive(1_500L)
            if (!musicActive && !isCurrentlyDucked) return@post

            val cur = runCatching { am.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(0)
            if (!isCurrentlyDucked || savedOriginalVolume < 0) {
                if (cur <= 1 && pct > 0) return@post
                savedOriginalVolume = cur
                lastAppliedVolume = cur
            }
            val baseVol = savedOriginalVolume
            val target = if (pct == 0) 0 else (baseVol * pct / 100f).roundToInt().coerceIn(1, baseVol)
            if (target >= baseVol) {
                if (!isCurrentlyDucked) resetState()
                return@post
            }

            targetDuckedVolume = target
            isCurrentlyDucked = true
            if (!isFadingDown && cur > target) {
                isFadingDown = true
                mainHandler.removeCallbacks(fadeDownRunnable)
                mainHandler.post(fadeDownRunnable)
            }
        }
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
