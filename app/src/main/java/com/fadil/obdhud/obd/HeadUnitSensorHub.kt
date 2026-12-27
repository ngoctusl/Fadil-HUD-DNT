package com.fadil.obdhud.obd

import android.app.ActivityManager
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Trung tâm thu thập dữ liệu cảm biến & phần cứng màn hình Android OXPRO X360 (UIS7862/FYT)
 * hoạt động 100% OFFLINE kể cả khi chưa cắm dongle OBD2 Vgate iCar Pro:
 * - IMU (Gia tốc kế): đo lực G phanh/tăng tốc/vào cua, phát hiện phanh gấp, cua gắt, xóc ổ gà.
 * - Nhiệt độ SoC / CPU màn hình OXPRO từ thermal_zone.
 * - RAM trống %, tín hiệu Wi-Fi Hotspot (Redmi K70), trạng thái phát nhạc & âm lượng.
 */
class HeadUnitSensorHub(context: Context) {

    data class Snapshot(
        val headUnitTempC: Int? = null,
        val freeRamPct: Int? = null,
        val wifiLevel: Int = -1,       // 0..4, -1 = offline
        val isOnline: Boolean = false,
        val isMusicPlaying: Boolean = false,
        val volumePct: Int = 0,
        val currentGForce: Double = 0.0,
        val peakBrakeG: Double = 0.0,
        val peakCornerG: Double = 0.0,
        val hardBrakeEventMs: Long = 0L,
        val sharpCornerEventMs: Long = 0L,
        val roughRoadEventMs: Long = 0L,
        val estimatedSteeringDeg: Int = 0,
        val steeringImuSource: String = ""
    )

    private val appContext = context.applicationContext
    private val sensorManager = appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val activityManager = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val connManager = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private var started = false
    val hasImuHardware: Boolean
        get() = sensorManager?.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION) != null || sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null
    private var usingLinearAccel = false
    private var usingHardwareGravity = false
    private val gravity = FloatArray(3)
    private var gravityInit = false

    @Volatile private var currentSpeedKmh: Int = 0
    @Volatile private var currentG: Double = 0.0
    @Volatile private var peakBrakeG: Double = 0.0
    @Volatile private var peakCornerG: Double = 0.0
    @Volatile private var lastHardBrakeMs: Long = 0L
    @Volatile private var lastSharpCornerMs: Long = 0L
    @Volatile private var lastRoughRoadMs: Long = 0L
    @Volatile private var smoothedYawRadPerSec: Double = 0.0
    @Volatile private var smoothedLatAx: Double = 0.0
    @Volatile private var hasGyroSample: Boolean = false

    private var lastSysPollMs: Long = 0L
    private var cachedThermalTempFile: File? = null
    private var thermalScanDone: Boolean = false
    private var cachedTempC: Int? = null
    private var cachedFreeRamPct: Int? = null
    private var cachedWifiLevel: Int = -1
    private var cachedOnline: Boolean = false
    private var cachedMusicPlaying: Boolean = false
    private var cachedVolumePct: Int = 0

    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val now = System.currentTimeMillis()
            if (event.sensor.type == Sensor.TYPE_GYROSCOPE) {
                // Trục xoay quanh phương thẳng đứng trên đầu ô tô (Y hoặc Z tùy lắp đặt) -> lấy trục lớn nhất
                val yaw = if (abs(event.values[1]) > abs(event.values[2])) event.values[1].toDouble() else event.values[2].toDouble()
                smoothedYawRadPerSec = smoothedYawRadPerSec * 0.72 + yaw * 0.28
                hasGyroSample = true
                return
            }
            if (event.sensor.type == Sensor.TYPE_GRAVITY) {
                gravity[0] = event.values[0]
                gravity[1] = event.values[1]
                gravity[2] = event.values[2]
                gravityInit = true
                return
            }
            val ax: Float
            val ay: Float
            val az: Float
            if (usingLinearAccel) {
                ax = event.values[0]
                ay = event.values[1]
                az = event.values[2]
            } else {
                if (!usingHardwareGravity || !gravityInit) {
                    val alpha = 0.85f
                    if (!gravityInit) {
                        gravity[0] = event.values[0]
                        gravity[1] = event.values[1]
                        gravity[2] = event.values[2]
                        gravityInit = true
                    } else {
                        gravity[0] = alpha * gravity[0] + (1f - alpha) * event.values[0]
                        gravity[1] = alpha * gravity[1] + (1f - alpha) * event.values[1]
                        gravity[2] = alpha * gravity[2] + (1f - alpha) * event.values[2]
                    }
                }
                ax = event.values[0] - gravity[0]
                ay = event.values[1] - gravity[1]
                az = event.values[2] - gravity[2]
            }

            val gTotal = sqrt((ax * ax + ay * ay + az * az).toDouble()) / 9.81
            val gLat = abs(ax.toDouble()) / 9.81
            val gLong = abs(az.toDouble()) / 9.81
            val gVert = abs(ay.toDouble()) / 9.81

            smoothedLatAx = smoothedLatAx * 0.75 + ax.toDouble() * 0.25
            currentG = gTotal
            // Chỉ ghi nhận đỉnh G-force và sự kiện phanh gấp/cua gắt/đường xóc khi xe thực sự đang chạy (>= 15 km/h),
            // tránh báo nhầm khi đóng sập cửa xe hoặc chạm mạnh vào màn hình lúc đang đỗ 0 km/h.
            if (currentSpeedKmh >= 15) {
                // Trên màn hình đặt dọc/nghiêng táp-lô: trục ngang là X, trục tiến/lùi là Z hoặc Y
                val brakeProxy = maxOf(gLong, gTotal * 0.85)
                if (brakeProxy > peakBrakeG) peakBrakeG = brakeProxy
                if (gLat > peakCornerG) peakCornerG = gLat

                if (brakeProxy >= 0.58) {
                    lastHardBrakeMs = now
                }
                if (gLat >= 0.52) {
                    lastSharpCornerMs = now
                }
                if (gVert >= 0.85) {
                    lastRoughRoadMs = now
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    fun start() {
        if (started) return
        started = true
        val sm = sensorManager ?: return
        val linear = sm.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
        if (linear != null) {
            usingLinearAccel = true
            runCatching { sm.registerListener(sensorListener, linear, SensorManager.SENSOR_DELAY_NORMAL) }
        } else {
            val accel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            if (accel != null) {
                usingLinearAccel = false
                runCatching { sm.registerListener(sensorListener, accel, SensorManager.SENSOR_DELAY_NORMAL) }
                val grav = sm.getDefaultSensor(Sensor.TYPE_GRAVITY)
                if (grav != null) {
                    usingHardwareGravity = true
                    runCatching { sm.registerListener(sensorListener, grav, SensorManager.SENSOR_DELAY_NORMAL) }
                } else {
                    usingHardwareGravity = false
                }
            }
        }
        val gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        if (gyro != null) {
            runCatching { sm.registerListener(sensorListener, gyro, SensorManager.SENSOR_DELAY_NORMAL) }
        }
    }

    fun stop() {
        if (!started) return
        started = false
        runCatching { sensorManager?.unregisterListener(sensorListener) }
    }

    fun updateVehicleSpeed(speedKmh: Int?) {
        currentSpeedKmh = (speedKmh ?: 0).coerceAtLeast(0)
    }

    fun resetTripPeaks() {
        peakBrakeG = 0.0
        peakCornerG = 0.0
    }

    fun getSnapshot(): Snapshot {
        val now = System.currentTimeMillis()
        if (now - lastSysPollMs >= 3000L) {
            lastSysPollMs = now
            cachedTempC = readSocTempC()
            cachedFreeRamPct = readFreeRamPct()
            val (online, wifiLvl) = readNetworkStatus()
            cachedOnline = online
            cachedWifiLevel = wifiLvl
            val am = audioManager
            cachedMusicPlaying = runCatching { am?.isMusicActive == true }.getOrDefault(false)
            cachedVolumePct = runCatching {
                val cur = am?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
                val max = am?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15
                if (max > 0) ((cur * 100) / max).coerceIn(0, 100) else 0
            }.getOrDefault(0)
        }

        return Snapshot(
            headUnitTempC = cachedTempC,
            freeRamPct = cachedFreeRamPct,
            wifiLevel = cachedWifiLevel,
            isOnline = cachedOnline,
            isMusicPlaying = cachedMusicPlaying,
            volumePct = cachedVolumePct,
            currentGForce = currentG,
            peakBrakeG = peakBrakeG,
            peakCornerG = peakCornerG,
            hardBrakeEventMs = lastHardBrakeMs,
            sharpCornerEventMs = lastSharpCornerMs,
            roughRoadEventMs = lastRoughRoadMs,
            estimatedSteeringDeg = estimateSteeringWheelDeg(),
            steeringImuSource = if (hasGyroSample) "Con quay" else if (hasImuHardware) "Gia tốc" else ""
        )
    }

    /**
     * Ước lượng góc đánh lái vô lăng (độ, âm = trái, dương = phải) từ cảm biến Con quay / Gia tốc ngang.
     */
    private fun estimateSteeringWheelDeg(): Int {
        return if (hasGyroSample) {
            // Tốc độ góc yaw (rad/s) quy đổi sang góc vô lăng xấp xỉ (tỷ số lái ~15.5:1)
            val deg = (smoothedYawRadPerSec * 240.0).toInt()
            if (abs(deg) < 6) 0 else deg.coerceIn(-480, 480)
        } else if (hasImuHardware) {
            val deg = (smoothedLatAx * 38.0).toInt()
            if (abs(deg) < 8) 0 else deg.coerceIn(-420, 420)
        } else {
            0
        }
    }

    private fun readSocTempC(): Int? {
        return runCatching {
            cachedThermalTempFile?.let { cachedFile ->
                if (cachedFile.canRead()) {
                    val raw = cachedFile.readText().trim().toDoubleOrNull()
                    if (raw != null) {
                        val tempC = if (raw > 200.0) (raw / 1000.0).toInt() else raw.toInt()
                        if (tempC in 20..115) return tempC
                    }
                }
                cachedThermalTempFile = null
            }
            if (thermalScanDone) return null
            thermalScanDone = true
            val dir = File("/sys/class/thermal")
            if (!dir.exists() || !dir.isDirectory) return null
            val zones = dir.listFiles { f -> f.name.startsWith("thermal_zone") } ?: return null
            var bestTemp: Int? = null
            var bestFile: File? = null
            for (z in zones) {
                val tempFile = File(z, "temp")
                if (!tempFile.canRead()) continue
                val raw = tempFile.readText().trim().toDoubleOrNull() ?: continue
                val tempC = if (raw > 200.0) (raw / 1000.0).toInt() else raw.toInt()
                if (tempC in 20..115) {
                    val typeName = runCatching { File(z, "type").readText().trim().lowercase() }.getOrDefault("")
                    if (typeName.contains("cpu") || typeName.contains("soc") || typeName.contains("tsens") || typeName.contains("thm")) {
                        cachedThermalTempFile = tempFile
                        return tempC
                    }
                    if (bestTemp == null || tempC > bestTemp) {
                        bestTemp = tempC
                        bestFile = tempFile
                    }
                }
            }
            if (bestFile != null) cachedThermalTempFile = bestFile
            bestTemp
        }.getOrNull()
    }

    private fun readFreeRamPct(): Int? {
        return runCatching {
            val am = activityManager ?: return null
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            if (info.totalMem <= 0L) return null
            ((info.availMem * 100L) / info.totalMem).toInt().coerceIn(0, 100)
        }.getOrNull()
    }

    @Suppress("DEPRECATION")
    private fun readNetworkStatus(): Pair<Boolean, Int> {
        return runCatching {
            val cm = connManager ?: return false to -1
            val net = cm.activeNetwork ?: return false to -1
            val caps = cm.getNetworkCapabilities(net) ?: return false to -1
            val online = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            if (!online) return false to -1
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                val rssi = runCatching { wifiManager?.connectionInfo?.rssi ?: -70 }.getOrDefault(-70)
                val level = WifiManager.calculateSignalLevel(rssi, 5).coerceIn(0, 4)
                true to level
            } else {
                true to 4
            }
        }.getOrDefault(false to -1)
    }
}
