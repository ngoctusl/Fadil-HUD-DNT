package com.fadil.obdhud.obd

import android.content.Context
import android.media.AudioManager
import android.os.SystemClock
import com.fadil.obdhud.data.PrefsManager
import java.util.Calendar
import kotlin.math.abs

/**
 * Tự động tăng/giảm âm lượng nhạc theo hoàn cảnh xe (Context-Aware Auto Volume):
 * - Giảm nhanh (-3 nấc, ~0.8s): Khi vào số lùi / Cam 360 để nghe rõ cảm biến & môi trường.
 * - Giảm nhanh (-2 nấc, ~1.0s): Khi có cửa xe đang mở.
 * - Giảm nhẹ (-1 nấc, ~4.0s): Lái đêm khuya đi chậm (22h-05h, <=35 km/h) hoặc đỗ nổ máy chờ >= 60s.
 * - Mức gốc (0 nấc): Đi phố bình thường (<=42 km/h).
 * - Tăng (+1 nấc, ~4.5s): Đường trường (>=60 km/h) hoặc trời mưa/sương mù đi >=45 km/h.
 * - Tăng (+2 nấc, ~4.5s): Cao tốc (>=85 km/h) hoặc leo đèo dốc gắt (>=50 km/h).
 *
 * Dùng phép cộng/trừ tương đối (delta) trong biên [-3..+2] nên luôn tôn trọng nút vặn tay của tài xế
 * và tự trả về đúng mức gốc khi hết hoàn cảnh đặc biệt hoặc khi tắt tính năng / ngủ ACC.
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
        onContextSample(speedKmh = speedKmh)
    }

    fun onContextSample(
        speedKmh: Int?,
        isReversing: Boolean = false,
        doorAjar: Boolean = false,
        isHeavyClimb: Boolean = false,
        isRainingOrFog: Boolean = false,
        idlingSec: Long = 0L,
        isRoughRoad: Boolean = false,
        hasActiveWarning: Boolean = false
    ) {
        if (!prefs.speedAutoVolumeEnabled) {
            if (appliedBoostSteps != 0) restoreBaseline()
            return
        }
        val am = audioManager ?: return
        if (speedKmh == null && !isReversing && !doorAjar && !hasActiveWarning) return
        val speed = speedKmh ?: 0
        val now = SystemClock.elapsedRealtime()
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val isLateNight = hour >= 22 || hour < 5

        val desiredBoost: Int
        val requiredHoldMs: Long
        when {
            isReversing -> {
                desiredBoost = -3
                requiredHoldMs = 800L
            }
            doorAjar || hasActiveWarning -> {
                desiredBoost = -2
                requiredHoldMs = 1000L
            }
            speed >= 85 || (isHeavyClimb && speed >= 50) -> {
                desiredBoost = 2
                requiredHoldMs = 4500L
            }
            speed >= 60 || (isRainingOrFog && speed >= 45) || (isRoughRoad && speed >= 25) -> {
                desiredBoost = 1
                requiredHoldMs = if (isRoughRoad) 2500L else 4500L
            }
            (isLateNight && speed <= 35) || (speed == 0 && idlingSec >= 60L) -> {
                desiredBoost = -1
                requiredHoldMs = 4000L
            }
            speed <= 42 -> {
                desiredBoost = 0
                requiredHoldMs = if (appliedBoostSteps < 0) 1800L else 3500L
            }
            else -> {
                // Vùng đệm 43..59 km/h: nếu vừa thoát trạng thái giảm (-3..-1) thì trả về 0, ngược lại giữ nguyên
                desiredBoost = if (appliedBoostSteps < 0) 0 else appliedBoostSteps
                requiredHoldMs = 2000L
            }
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

        if (now - pendingSinceMs < requiredHoldMs) return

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
            if (mcuVol == 0 && delta < 0) {
                if (desiredBoost == 0) {
                    appliedBoostSteps = 0
                    pendingTargetBoost = 0
                    pendingSinceMs = 0L
                    appliedViaMcu = false
                }
                return
            }
            if (mcuVol == 0 && appliedBoostSteps == 0 && delta > 0) {
                // Người dùng đang tắt tiếng (mute = 0) -> không tự bật to lên
                return
            }
            // Sàn an toàn tuyệt đối: KHÔNG BAO GIỜ tự hạ loa MCU xuống dưới mức 4 để tránh làm mất tiếng giọng nói trợ lý!
            val safeSteps = if (delta < 0 && mcuVol != null) {
                val maxDrop = (mcuVol - 4).coerceAtLeast(0)
                abs(delta).coerceAtMost(maxDrop)
            } else {
                abs(delta)
            }
            if (safeSteps == 0) {
                pendingSinceMs = 0L
                return
            }
            val signedApplied = if (delta > 0) safeSteps else -safeSteps
            val ok = runCatching {
                FytSyuCanbusBridge.stepMcuVolumeIpc(
                    isRaise = delta > 0,
                    steps = safeSteps
                )
            }.getOrDefault(false)
            if (ok) {
                appliedBoostSteps = (appliedBoostSteps + signedApplied).coerceIn(-3, 2)
                appliedViaMcu = appliedBoostSteps != 0
                pendingSinceMs = 0L
                return
            }
        }

        val currentVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (maxVol <= 0) return
        if (currentVol == 0 && appliedBoostSteps == 0) {
            // Đang mute hoàn toàn -> tôn trọng trạng thái im lặng
            return
        }

        val minAllowed = if (desiredBoost < 0) 3.coerceAtMost(currentVol) else 1
        val targetVol = (currentVol + delta).coerceIn(minAllowed, maxVol)
        val actualDelta = targetVol - currentVol
        runCatching {
            if (actualDelta != 0) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
            }
            appliedBoostSteps = (appliedBoostSteps + actualDelta).coerceIn(-3, 2)
            appliedViaMcu = false
            pendingSinceMs = 0L
        }
    }

    fun restoreBaseline() {
        if (appliedBoostSteps == 0) return
        val deltaToRestore = -appliedBoostSteps
        if (appliedViaMcu && FytSyuCanbusBridge.isConnected) {
            val mcuVol = FytSyuCanbusBridge.liveMcuVolume
            if (mcuVol == null || mcuVol > 0 || deltaToRestore > 0) {
                runCatching {
                    FytSyuCanbusBridge.stepMcuVolumeIpc(
                        isRaise = deltaToRestore > 0,
                        steps = abs(deltaToRestore)
                    )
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
        val restored = (currentVol + deltaToRestore).coerceIn(0, maxVol)
        runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, restored, 0) }
        appliedBoostSteps = 0
        pendingTargetBoost = 0
        pendingSinceMs = 0L
        appliedViaMcu = false
    }
}
