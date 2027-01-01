package com.fadil.obdhud.obd

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Bộ thu dữ liệu GPS chuẩn xác từ đầu Android OXPRO X360 (100% offline):
 * - Tách riêng hoàn toàn GPS vệ tinh (tốc độ, di chuyển, la bàn, độ cao, độ dốc) khỏi định vị mạng (chỉ dự phòng tọa độ Lat/Lon).
 * - Lọc trôi GPS khi đỗ xe (< 3 km/h -> 0), loại bỏ gai độ cao bất thường và dùng hồi quy tuyến tính (OLS)
 *   trên cửa sổ trượt 65–110m quãng đường di chuyển thực tế để đo độ dốc lên/xuống chuẩn ngay cả trên đèo dốc Sơn La.
 */
class GpsElevationTracker(context: Context) {

    companion object {
        @Volatile var liveLat: Double? = null
            private set
        @Volatile var liveLon: Double? = null
            private set
        @Volatile var liveFixTimeMs: Long = 0L
            private set

        fun getFreshLiveCoords(maxAgeMs: Long = 15L * 60L * 1000L): Pair<Double, Double>? {
            val la = liveLat ?: return null
            val lo = liveLon ?: return null
            if (la == 0.0 && lo == 0.0) return null
            if (System.currentTimeMillis() - liveFixTimeMs > maxAgeMs) return null
            return la to lo
        }
    }

    private data class AltSample(
        val cumDistM: Double,
        val altM: Double,
        val timeMs: Long
    )

    private val appContext = context.applicationContext
    private val locationManager =
        appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager

    @Volatile var currentAltitudeM: Int? = null
        private set
    @Volatile var currentSlopePct: Double? = null
        private set
    @Volatile var currentSpeedKmh: Int? = null
        private set
    @Volatile var currentBearingDeg: Float? = null
        private set
    @Volatile var currentHeadingVi: String = ""
        private set
    @Volatile var currentAccuracyM: Int? = null
        private set
    @Volatile var lastLat: Double? = null
        private set
    @Volatile var lastLon: Double? = null
        private set
    @Volatile var lastFixTimeMs: Long = 0L
        private set

    private var lastGpsElapsedNanos: Long = 0L
    private var lastGpsLoc: Location? = null
    private var lastGpsTimeMs: Long = 0L
    private var stoppedSinceMs: Long = 0L
    private var cumDistM: Double = 0.0
    private var smoothedAltM: Double? = null
    private var altKalmanErr: Double = 9.0
    private var smoothedSlopePct: Double? = null
    private val altWindow = ArrayDeque<AltSample>()
    private var isListening = false

    private val gpsListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            if (location.provider != LocationManager.GPS_PROVIDER) return
            val elapsedNanos = location.elapsedRealtimeNanos
            if (elapsedNanos > 0L && elapsedNanos <= lastGpsElapsedNanos) return
            lastGpsElapsedNanos = elapsedNanos

            val now = System.currentTimeMillis()
            val prevLoc = lastGpsLoc
            val prevTimeMs = lastGpsTimeMs
            val dtSec = if (prevTimeMs > 0L) ((now - prevTimeMs) / 1000.0) else 0.0
            lastFixTimeMs = now
            lastGpsTimeMs = now

            val acc = if (location.hasAccuracy()) location.accuracy else 99f
            if (location.hasAccuracy()) {
                currentAccuracyM = acc.roundToInt()
            }
            if (acc <= 45f) {
                lastLat = location.latitude
                lastLon = location.longitude
                liveLat = location.latitude
                liveLon = location.longitude
                liveFixTimeMs = now
            }

            // 1) Tính tốc độ GPS chuẩn, chống kẹt tốc cũ & lọc trôi GPS khi đứng yên
            val stepDistM = if (prevLoc != null && dtSec in 0.4..6.0) {
                prevLoc.distanceTo(location).toDouble()
            } else 0.0

            val rawKmh: Int = when {
                location.hasSpeed() && acc <= 30f -> (location.speed * 3.6f).roundToInt()
                prevLoc != null && dtSec in 0.8..4.5 && acc <= 20f -> ((stepDistM / dtSec) * 3.6).roundToInt()
                else -> 0
            }
            val driftFloor = if (acc > 20f) 5 else 3
            val cleanKmh = if (rawKmh < driftFloor) 0 else rawKmh.coerceAtMost(220)
            currentSpeedKmh = cleanKmh

            if (location.hasBearing() && cleanKmh >= 5 && acc <= 25f) {
                currentBearingDeg = location.bearing
                currentHeadingVi = bearingToVietnamese(location.bearing)
            }

            // 2) Khi xe dừng -> xóa dần độ dốc cũ và đặt lại cửa sổ trượt để không báo dốc ảo lúc đỗ
            if (cleanKmh < 3) {
                if (stoppedSinceMs == 0L) stoppedSinceMs = now
                if (now - stoppedSinceMs >= 6_000L) {
                    currentSlopePct = 0.0
                    smoothedSlopePct = 0.0
                    altWindow.clear()
                }
            } else {
                stoppedSinceMs = 0L
            }

            lastGpsLoc = location

            // 3) Lọc độ cao GPS vệ tinh nghiêm ngặt (chặn sai số ngang/dọc kém và gai độ cao bất thường)
            if (!location.hasAltitude() || acc > 22f) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && location.hasVerticalAccuracy()) {
                if (location.verticalAccuracyMeters > 20f) return
            }

            val rawAlt = location.altitude
            val prevAlt = smoothedAltM
            if (prevAlt != null && dtSec > 0.1) {
                val maxPlausibleDeltaM = maxOf(5.0, dtSec * 4.5)
                if (abs(rawAlt - prevAlt) > maxPlausibleDeltaM) {
                    // Gai nhiễu vệ tinh đột biến -> bỏ qua mẫu này
                    return
                }
            }
            // Bộ lọc Kalman 1D cho độ cao GPS (tự thích nghi theo sai số đứng vệ tinh, mượt dưới tán cây/vách núi Sơn La)
            val measSigma = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && location.hasVerticalAccuracy()) {
                location.verticalAccuracyMeters.toDouble().coerceIn(2.0, 20.0)
            } else {
                (acc.toDouble() * 1.35).coerceIn(3.0, 20.0)
            }
            val measVarR = measSigma * measSigma
            val alt = if (prevAlt == null) {
                altKalmanErr = measVarR
                rawAlt
            } else {
                val procStep = (dtSec.coerceIn(0.5, 5.0) * (if (cleanKmh >= 6) 0.85 else 0.15))
                val predErr = altKalmanErr + procStep * procStep
                val kGain = predErr / (predErr + measVarR)
                altKalmanErr = (1.0 - kGain) * predErr
                prevAlt + kGain * (rawAlt - prevAlt)
            }
            smoothedAltM = alt
            currentAltitudeM = alt.roundToInt()

            // 4) Chỉ tính độ dốc khi xe thực sự đang di chuyển (>= 6 km/h) và có quãng đường hợp lệ
            if (cleanKmh < 6 || prevLoc == null) return
            if (dtSec > 8.0) {
                // Mất tín hiệu GPS kéo dài -> làm mới cửa sổ độ dốc
                altWindow.clear()
                cumDistM = 0.0
                altWindow.addLast(AltSample(0.0, alt, now))
                return
            }
            if (stepDistM < 1.5 || stepDistM > maxOf(60.0, dtSec * 65.0)) return

            cumDistM += stepDistM
            altWindow.addLast(AltSample(cumDistM, alt, now))

            // Giữ cửa sổ trượt dài ~85–110m (hoặc tối đa 35 giây) để hồi quy tuyến tính triệt tiêu nhiễu đứng GPS
            while (altWindow.size > 4 &&
                ((cumDistM - altWindow.first().cumDistM) > 110.0 || (now - altWindow.first().timeMs) > 35_000L)
            ) {
                altWindow.removeFirst()
            }

            val spanDistM = cumDistM - altWindow.first().cumDistM
            if (altWindow.size >= 4 && spanDistM >= 60.0) {
                val olsGrade = computeOlsSlopePct(altWindow)?.coerceIn(-22.0, 22.0) ?: return
                val blended = smoothedSlopePct?.let { it * 0.55 + olsGrade * 0.45 } ?: olsGrade
                smoothedSlopePct = blended
                // Vùng chết ±1.8% -> coi là đường bằng (0.0%) để không nhảy +1%/-1% liên tục trên đường phẳng
                currentSlopePct = if (abs(blended) < 1.8) 0.0 else blended
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    // Định vị mạng CHỈ dùng để lấy tọa độ Lat/Lon dự phòng khi chưa có GPS vệ tinh (tuyệt đối không chạm vào tốc độ, độ cao hay độ dốc!)
    private val networkFallbackListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            val now = System.currentTimeMillis()
            if (now - lastGpsTimeMs < 20_000L) return
            if (!location.hasAccuracy() || location.accuracy <= 100f) {
                lastLat = location.latitude
                lastLon = location.longitude
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    private fun computeOlsSlopePct(samples: ArrayDeque<AltSample>): Double? {
        val n = samples.size
        if (n < 4) return null
        val d0 = samples.first().cumDistM
        var sumX = 0.0
        var sumY = 0.0
        for (s in samples) {
            sumX += (s.cumDistM - d0)
            sumY += s.altM
        }
        val meanX = sumX / n
        val meanY = sumY / n
        var num = 0.0
        var den = 0.0
        for (s in samples) {
            val dx = (s.cumDistM - d0) - meanX
            val dy = s.altM - meanY
            num += dx * dy
            den += dx * dx
        }
        if (den < 100.0) return null
        return (num / den) * 100.0
    }

    fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    @SuppressLint("MissingPermission")
    fun start() {
        val lm = locationManager ?: return
        if (isListening || !hasLocationPermission()) return
        runCatching {
            var bestInit: Location? = null
            for (prov in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                val loc = runCatching { lm.getLastKnownLocation(prov) }.getOrNull() ?: continue
                if (loc.latitude == 0.0 && loc.longitude == 0.0) continue
                if (bestInit == null || loc.time > bestInit.time) {
                    bestInit = loc
                }
            }
            bestInit?.let { loc ->
                lastLat = loc.latitude
                lastLon = loc.longitude
                if (loc.provider == LocationManager.GPS_PROVIDER && loc.hasAltitude() && (!loc.hasAccuracy() || loc.accuracy <= 35f)) {
                    currentAltitudeM = loc.altitude.roundToInt()
                }
            }
            val providers = lm.allProviders
            if (providers.contains(LocationManager.GPS_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, gpsListener, Looper.getMainLooper())
                isListening = true
            }
            if (providers.contains(LocationManager.NETWORK_PROVIDER)) {
                runCatching {
                    lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 15_000L, 30f, networkFallbackListener, Looper.getMainLooper())
                    isListening = true
                }
            }
        }
    }

    fun stop() {
        val lm = locationManager ?: return
        if (!isListening) return
        runCatching { lm.removeUpdates(gpsListener) }
        runCatching { lm.removeUpdates(networkFallbackListener) }
        isListening = false
    }

    fun reset() {
        lastGpsElapsedNanos = 0L
        lastGpsLoc = null
        lastGpsTimeMs = 0L
        stoppedSinceMs = 0L
        cumDistM = 0.0
        smoothedAltM = null
        altKalmanErr = 9.0
        smoothedSlopePct = null
        currentSlopePct = null
        altWindow.clear()
    }

    private fun bearingToVietnamese(deg: Float): String {
        val norm = ((deg % 360f) + 360f) % 360f
        return when {
            norm < 22.5f || norm >= 337.5f -> "Bắc"
            norm < 67.5f -> "Đông Bắc"
            norm < 112.5f -> "Đông"
            norm < 157.5f -> "Đông Nam"
            norm < 202.5f -> "Nam"
            norm < 247.5f -> "Tây Nam"
            norm < 292.5f -> "Tây"
            else -> "Tây Bắc"
        }
    }
}
