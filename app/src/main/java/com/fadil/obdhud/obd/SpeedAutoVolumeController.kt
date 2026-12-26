package com.fadil.obdhud.obd

import android.content.Context
import android.media.AudioManager
import com.fadil.obdhud.data.PrefsManager

/**
 * Tự động điều chỉnh âm lượng nhạc theo tốc độ xe (Speed-Sensitive Volume Control - SDVC):
 * - Dưới 42 km/h: trả về mức âm lượng gốc.
 * - Từ 60 km/h: nhích +1 nấc để bù tiếng ồn lốp & gió.
 * - Từ 85 km/h: nhích +2 nấc.
 * - Dùng phép cộng/trừ tương đối (delta) và ghi nhận nấc thực tế đã tăng để luôn tôn trọng
 *   khi người dùng tự vặn núm/phím âm lượng tay và không bao giờ tụt quá mức gốc.
 */
class SpeedAutoVolumeController(
    context: Context,
    private val prefs: PrefsManager
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private var appliedBoostSteps = 0
    private var pendingTargetBoost = 0
    private var pendingSinceMs = 0L

    fun onSpeedSample(speedKmh: Int?) {
        if (!prefs.speedAutoVolumeEnabled) {
            if (appliedBoostSteps != 0) restoreBaseline()
            return
        }
        val am = audioManager ?: return
        val speed = speedKmh ?: return
        val now = System.currentTimeMillis()

        val desiredBoost = when {
            speed >= 85 -> 2
            speed >= 60 -> 1
            speed <= 42 -> 0
            else -> appliedBoostSteps
        }

        if (desiredBoost == appliedBoostSteps) {
            pendingTargetBoost = appliedBoostSteps
            pendingSinceMs = 0L
            return
        }

        if (pendingTargetBoost != desiredBoost) {
            pendingTargetBoost = desiredBoost
            pendingSinceMs = now
            return
        }

        // Chờ ổn định 5 giây trước khi đổi nấc âm lượng (chống nhấp nháy)
        if (now - pendingSinceMs < 5000L) return

        val audioMode = runCatching { am.mode }.getOrDefault(AudioManager.MODE_NORMAL)
        if (audioMode == AudioManager.MODE_IN_CALL ||
            audioMode == AudioManager.MODE_IN_COMMUNICATION ||
            audioMode == AudioManager.MODE_RINGTONE
        ) {
            return
        }
        val currentVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (maxVol <= 0) return
        if (currentVol == 0) {
            if (desiredBoost == 0) {
                appliedBoostSteps = 0
                pendingTargetBoost = 0
                pendingSinceMs = 0L
            }
            return
        }

        val delta = desiredBoost - appliedBoostSteps
        val targetVol = (currentVol + delta).coerceIn(1, maxVol)
        val actualDelta = targetVol - currentVol
        runCatching {
            if (actualDelta != 0) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
            }
            appliedBoostSteps = (appliedBoostSteps + actualDelta).coerceIn(0, 2)
            pendingSinceMs = 0L
        }
    }

    fun restoreBaseline() {
        val am = audioManager ?: return
        if (appliedBoostSteps == 0) return
        val currentVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val restored = (currentVol - appliedBoostSteps).coerceIn(0, maxVol)
        runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, restored, 0) }
        appliedBoostSteps = 0
        pendingTargetBoost = 0
        pendingSinceMs = 0L
    }
}
