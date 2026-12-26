package com.fadil.obdhud.obd

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlin.math.roundToInt

/**
 * Bộ thu dữ liệu GPS toàn diện từ đầu Android OXPRO X360 (100% offline):
 * - Tốc độ thực GPS (km/h), La bàn 8 hướng tiếng Việt, Sai số GPS (m).
 * - Độ cao (m), Độ dốc mặt đường (%) lọc nhiễu EMA.
 * - Tọa độ Lat/Lon phục vụ tự động ghim vị trí đỗ xe.
 */
class GpsElevationTracker(context: Context) {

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

    private var smoothedAltM: Double? = null
    private var smoothedSlopePct: Double? = null
    private var lastAnchorLoc: Location? = null
    private var lastAnchorAltM: Double? = null
    private var isListening = false

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            val now = System.currentTimeMillis()
            lastFixTimeMs = now
            if (location.hasAccuracy()) {
                currentAccuracyM = location.accuracy.roundToInt()
            }
            if (!location.hasAccuracy() || location.accuracy <= 45f) {
                lastLat = location.latitude
                lastLon = location.longitude
            }
            if (location.hasSpeed()) {
                val kmh = (location.speed * 3.6f).roundToInt()
                // Lọc trôi GPS khi xe đứng yên (< 2 km/h -> 0)
                currentSpeedKmh = if (kmh < 2) 0 else kmh.coerceAtMost(220)
            }
            if (location.hasBearing() && (currentSpeedKmh ?: 0) >= 3) {
                currentBearingDeg = location.bearing
                currentHeadingVi = bearingToVietnamese(location.bearing)
            }
            if (!location.hasAltitude()) return
            if (location.hasAccuracy() && location.accuracy > 35f) return

            val rawAlt = location.altitude
            val alt = smoothedAltM?.let { it * 0.72 + rawAlt * 0.28 } ?: rawAlt
            smoothedAltM = alt
            currentAltitudeM = alt.toInt()

            val prev = lastAnchorLoc
            val prevAlt = lastAnchorAltM
            if (prev == null || prevAlt == null) {
                lastAnchorLoc = location
                lastAnchorAltM = alt
                return
            }

            val distM = prev.distanceTo(location).toDouble()
            if (distM >= 18.0) {
                // Dùng hiệu độ cao đã lọc EMA giữa 2 điểm neo để tránh nhiễu nhảy dốc ảo
                val dAlt = alt - prevAlt
                val rawGrade = (dAlt / distM * 100.0).coerceIn(-25.0, 25.0)
                val grade = smoothedSlopePct?.let { it * 0.65 + rawGrade * 0.35 } ?: rawGrade
                smoothedSlopePct = grade
                currentSlopePct = grade
                lastAnchorLoc = location
                lastAnchorAltM = alt
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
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
            for (prov in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)) {
                val loc = runCatching { lm.getLastKnownLocation(prov) }.getOrNull() ?: continue
                if (loc.latitude == 0.0 && loc.longitude == 0.0) continue
                if (bestInit == null || loc.time > bestInit.time) {
                    bestInit = loc
                }
            }
            bestInit?.let { loc ->
                lastLat = loc.latitude
                lastLon = loc.longitude
                if (loc.hasAltitude() && (!loc.hasAccuracy() || loc.accuracy <= 80f)) {
                    currentAltitudeM = loc.altitude.toInt()
                }
            }
            val providers = lm.allProviders
            if (providers.contains(LocationManager.GPS_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, listener, Looper.getMainLooper())
                isListening = true
            }
            if (providers.contains(LocationManager.NETWORK_PROVIDER)) {
                runCatching {
                    lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 8_000L, 15f, listener, Looper.getMainLooper())
                    isListening = true
                }
            }
            if (providers.contains(LocationManager.PASSIVE_PROVIDER)) {
                runCatching {
                    lm.requestLocationUpdates(LocationManager.PASSIVE_PROVIDER, 5_000L, 10f, listener, Looper.getMainLooper())
                    isListening = true
                }
            }
        }
    }

    fun stop() {
        val lm = locationManager ?: return
        if (!isListening) return
        runCatching { lm.removeUpdates(listener) }
        isListening = false
    }

    fun reset() {
        lastAnchorLoc = null
        lastAnchorAltM = null
        smoothedAltM = null
        smoothedSlopePct = null
        currentSlopePct = null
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
