package com.fadil.obdhud.obd

import android.content.Context
import android.media.AudioManager
import android.os.SystemClock
import com.fadil.obdhud.data.PrefsManager
import kotlin.math.abs

/**
 * Tự động điều chỉnh âm lượng nhạc theo tốc độ xe (Speed-Sensitive Volume Control - SDVC):
 * - Dưới 42 km/h: trả về mức âm lượng gốc.
 * - Từ 60 km/h: nhích +1 nấc để bù tiếng ồn lốp & gió.
 * - Từ 85 km/h: nhích +2 nấc.
 * - Dùng phép cộng/trừ tương đối (delta) và ghi nhận nấc thực tế đã tăng để luôn tôn trọng
 *   khi người dùng tự vặn núm/phím âm lượng tay và không bao giờ tụt quá mức gốc.
 * - Hỗ trợ đồng bộ trực tiếp loa phần cứng MCU trên đầu OXPRO X360 / FYT (qua FytSyuCanbusBridge)
 *   và fallback sang Android AudioManager.STREAM_MUSIC trên điện thoại/đầu thường.
 */
class SpeedAutoVolumeController(
    context: Context,
    private val prefs: PrefsManager
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private var appliedBoostSteps = 0
    private var pendingTargetBoost = 0
    private var pendingSinceMs = 0L
    private var appliedViaMcu = false

    fun onSpeedSample(speedKmh: Int?) {
        if (!prefs.speedAutoVolumeEnabled) {
            if (appliedBoostSteps != 0) restoreBaseline()
            return
        }
        val am = audioManager ?: return
        val speed = speedKmh ?: return
        val now = SystemClock.elapsedRealtime()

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

        // Chờ ổn định 5 giây theo đồng hồ monotonic (không bị lệch khi GPS/NTP đồng bộ giờ sau S3 sleep)
        if (now - pendingSinceMs < 5000L) return

        val audioMode = runCatching { am.mode }.getOrDefault(AudioManager.MODE_NORMAL)
        if (audioMode == AudioManager.MODE_IN_CALL ||
            audioMode == AudioManager.MODE_IN_COMMUNICATION ||
            audioMode == AudioManager.MODE_RINGTONE
        ) {
            return
        }

        val delta = desiredBoost - appliedBoostSteps
        if (delta == 0) {
            pendingSinceMs = 0L
            return
        }

        // Ưu tiên điều khiển trực tiếp loa MCU phần cứng trên đầu OXPRO X360 / FYT
        if (FytSyuCanbusBridge.isConnected) {
            val mcuVol = FytSyuCanbusBridge.liveMcuVolume
            if (mcuVol == 0) {
                if (desiredBoost == 0) {
                    appliedBoostSteps = 0
                    pendingTargetBoost = 0
                    pendingSinceMs = 0L
                    appliedViaMcu = false
                }
                return
            }
            val ok = runCatching {
                FytSyuCanbusBridge.stepMcuVolumeIpc(
                    isRaise = delta > 0,
                    steps = abs(delta)
                )
            }.getOrDefault(false)
            if (ok) {
                appliedBoostSteps = desiredBoost.coerceIn(0, 2)
                appliedViaMcu = appliedBoostSteps > 0
                pendingSinceMs = 0L
                return
            }
        }

        val currentVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (maxVol <= 0) return
        if (currentVol == 0) {
            if (desiredBoost == 0) {
                appliedBoostSteps = 0
                pendingTargetBoost = 0
                pendingSinceMs = 0L
                appliedViaMcu = false
            }
            return
        }

        val targetVol = (currentVol + delta).coerceIn(1, maxVol)
        val actualDelta = targetVol - currentVol
        runCatching {
            if (actualDelta != 0) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
            }
            appliedBoostSteps = (appliedBoostSteps + actualDelta).coerceIn(0, 2)
            appliedViaMcu = false
            pendingSinceMs = 0L
        }
    }

    fun restoreBaseline() {
        if (appliedBoostSteps == 0) return
        val stepsToDrop = appliedBoostSteps
        if (appliedViaMcu && FytSyuCanbusBridge.isConnected) {
            val mcuVol = FytSyuCanbusBridge.liveMcuVolume
            if (mcuVol == null || mcuVol > 0) {
                runCatching {
                    FytSyuCanbusBridge.stepMcuVolumeIpc(isRaise = false, steps = stepsToDrop)
                }
            }
            appliedBoostSteps = 0
            pendingTargetBoost = 0
            pendingSinceMs = 0L
            appliedViaMcu = false
            return
        }
        val am = audioManager ?: return
        val currentVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val restored = (currentVol - stepsToDrop).coerceIn(0, maxVol)
        runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, restored, 0) }
        appliedBoostSteps = 0
        pendingTargetBoost = 0
        pendingSinceMs = 0L
        appliedViaMcu = false
    }
}
