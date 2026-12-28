package com.fadil.obdhud.alert

import android.content.Context
import com.fadil.obdhud.data.PrefsManager

/**
 * Đã vô hiệu hóa hoàn toàn theo yêu cầu (v3.55.63):
 * Không tự động hạ nhỏ nhạc khi mic phát hiện giọng nói (chỉ giữ hạ nhạc khi TTS trả lời).
 */
class SmoothMusicDuckController(
    @Suppress("UNUSED_PARAMETER") context: Context,
    @Suppress("UNUSED_PARAMETER") private val prefs: PrefsManager
) {
    companion object {
        @Volatile
        var isCurrentlyDucked: Boolean = false
            private set

        @Volatile
        var savedOriginalVolume: Int = -1
            private set

        fun onTtsFinished() {
            isCurrentlyDucked = false
            savedOriginalVolume = -1
        }
    }

    fun onEarlyVoiceOnset() {}
    fun onHumanVoiceDetected() {}
    fun onHumanVoiceEnded() {}
    fun onForcePushToTalkDuck() {}
    fun restoreImmediately() {}
}
