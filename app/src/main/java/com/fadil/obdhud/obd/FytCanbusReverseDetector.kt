package com.fadil.obdhud.obd

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat

/**
 * Bộ nhận diện hộp Canbus vào số lùi (Camera 360) trên đầu Android FYT / UIS7862 / OXPRO X360:
 * - Lắng nghe thụ động các broadcast số lùi / backcar phổ biến của nền tảng FYT, SYU, OXPRO, Microntek.
 * - Khi vào số R (Camera 360 bật lên): báo service ẩn tạm thanh HUD nổi và viền LED để không che vạch đánh lái 360.
 * - Khi về D/P: tự khôi phục đúng trạng thái HUD & LED trước đó.
 * - Có bộ hẹn giờ an toàn 90 giây tự khôi phục đề phòng firmware chỉ gửi gói bắt đầu lùi mà không gửi gói kết thúc.
 */
class FytCanbusReverseDetector(
    context: Context,
    private val onReverseStateChanged: (inReverse: Boolean) -> Unit
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var registered = false
    @Volatile
    var isInReverse: Boolean = false
        private set

    @Volatile
    var lastCanbusSteeringDeg: Int? = null
        private set

    @Volatile
    var lastCanbusSteeringMs: Long = 0L
        private set

    fun getFreshSteeringAngleDeg(maxAgeMs: Long = 10_000L): Int? {
        val deg = lastCanbusSteeringDeg ?: return null
        return if (System.currentTimeMillis() - lastCanbusSteeringMs <= maxAgeMs) deg else null
    }

    private val safetyRestoreRunnable = Runnable {
        if (isInReverse) {
            setReverseState(false)
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            parseSteeringIntent(intent)?.let { deg ->
                lastCanbusSteeringDeg = deg.coerceIn(-540, 540)
                lastCanbusSteeringMs = System.currentTimeMillis()
            }
            val detected = parseReverseIntent(action, intent) ?: return
            setReverseState(detected)
        }
    }

    fun start() {
        if (registered) return
        val filter = IntentFilter().apply {
            REVERSE_ACTIONS.forEach { addAction(it) }
            STEERING_ACTIONS.forEach { addAction(it) }
        }
        runCatching {
            ContextCompat.registerReceiver(
                appContext,
                receiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
            registered = true
        }
    }

    fun stop() {
        mainHandler.removeCallbacks(safetyRestoreRunnable)
        if (registered) {
            runCatching { appContext.unregisterReceiver(receiver) }
            registered = false
        }
        if (isInReverse) {
            isInReverse = false
            onReverseStateChanged(false)
        }
    }

    private fun setReverseState(inRev: Boolean) {
        if (isInReverse == inRev) {
            if (inRev) {
                mainHandler.removeCallbacks(safetyRestoreRunnable)
                mainHandler.postDelayed(safetyRestoreRunnable, SAFETY_TIMEOUT_MS)
            }
            return
        }
        isInReverse = inRev
        mainHandler.removeCallbacks(safetyRestoreRunnable)
        if (inRev) {
            mainHandler.postDelayed(safetyRestoreRunnable, SAFETY_TIMEOUT_MS)
        }
        mainHandler.post { onReverseStateChanged(inRev) }
    }

    private fun parseSteeringIntent(intent: Intent): Int? {
        val extras = intent.extras ?: return null
        val keys = listOf("steering_angle", "steeringAngle", "wheel_angle", "track_angle", "turn_angle", "angle", "track")
        for (k in keys) {
            if (!extras.containsKey(k)) continue
            val v = extras.get(k) ?: continue
            val raw = when (v) {
                is Int -> v
                is Float -> v.toInt()
                is Double -> v.toInt()
                is Long -> v.toInt()
                is String -> v.trim().toDoubleOrNull()?.toInt()
                else -> null
            } ?: continue
            // Một số hộp Canbus gửi góc ở thang 0..1080 (tâm 540) hoặc -540..540
            return if (raw in 541..1080) raw - 540 else raw
        }
        return null
    }

    private fun parseReverseIntent(action: String, intent: Intent): Boolean? {
        val low = action.lowercase()
        if (low.endsWith("backcar_start") || low.endsWith("reverse_start") || low.endsWith("backcar.on")) {
            return true
        }
        if (low.endsWith("backcar_stop") || low.endsWith("reverse_stop") || low.endsWith("backcar.off") || low.endsWith("backcar_exit")) {
            return false
        }
        val extras = intent.extras ?: return null
        val keys = listOf("reverse", "backcar", "isReverse", "state", "status", "value", "cmd", "back")
        for (k in keys) {
            if (!extras.containsKey(k)) continue
            val v = extras.get(k) ?: continue
            when (v) {
                is Boolean -> return v
                is Int -> return v == 1
                is Long -> return v == 1L
                is String -> {
                    val s = v.trim().lowercase()
                    if (s == "1" || s == "true" || s == "on" || s == "start" || s == "enter") return true
                    if (s == "0" || s == "false" || s == "off" || s == "stop" || s == "exit") return false
                }
            }
        }
        return null
    }

    companion object {
        private const val SAFETY_TIMEOUT_MS = 90_000L
        private val REVERSE_ACTIONS = listOf(
            "com.syu.ms.action.REVERSE",
            "com.syu.car.reverse",
            "com.syu.backcar",
            "com.fyt.car.reverse",
            "com.fyt.action.BACKCAR",
            "com.fyt.backcar.start",
            "com.fyt.backcar.stop",
            "com.microntek.backcar",
            "com.microntek.reverse",
            "com.android.ecar.reverse",
            "android.intent.action.BACKCAR_START",
            "android.intent.action.BACKCAR_STOP",
            "android.intent.action.CAR_REVERSE"
        )
        private val STEERING_ACTIONS = listOf(
            "com.syu.canbus.STEERING",
            "com.syu.car.steering",
            "com.syu.ms.action.STEERING",
            "com.fyt.canbus.steering",
            "com.fyt.car.steering",
            "com.ts.canbus.STEERING",
            "com.microntek.canbus.steering",
            "com.android.canbus.steering"
        )
    }
}
