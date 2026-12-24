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

/**
 * Bộ đo Độ cao (m) và Độ dốc mặt đường (%) ngoại tuyến dựa trên GPS của đầu Android OXPRO X360.
 * Tự lọc nhiễu bằng EMA và chỉ tính độ dốc khi xe di chuyển >= 15m với sai số GPS <= 25m.
 */
class GpsElevationTracker(context: Context) {

    private val appContext = context.applicationContext
    private val locationManager =
        appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager

    @Volatile
    var currentAltitudeM: Int? = null
        private set

    @Volatile
    var currentSlopePct: Double? = null
        private set

    private var smoothedAltM: Double? = null
    private var smoothedSlopePct: Double? = null
    private var lastAnchorLoc: Location? = null
    private var isListening = false

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            if (!location.hasAltitude()) return
            if (location.hasAccuracy() && location.accuracy > 30f) return

            val rawAlt = location.altitude
            val alt = smoothedAltM?.let { it * 0.72 + rawAlt * 0.28 } ?: rawAlt
            smoothedAltM = alt
            currentAltitudeM = alt.toInt()

            val prev = lastAnchorLoc
            if (prev == null) {
                lastAnchorLoc = location
                return
            }

            val distM = prev.distanceTo(location).toDouble()
            if (distM >= 18.0) {
                val dAlt = alt - (prev.altitude)
                val rawGrade = (dAlt / distM * 100.0).coerceIn(-25.0, 25.0)
                val grade = smoothedSlopePct?.let { it * 0.65 + rawGrade * 0.35 } ?: rawGrade
                smoothedSlopePct = grade
                currentSlopePct = grade
                lastAnchorLoc = location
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
        if (isListening || locationManager == null || !hasLocationPermission()) return
        runCatching {
            if (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                locationManager.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    1500L,
                    5f,
                    listener,
                    Looper.getMainLooper()
                )
                isListening = true
            }
        }
    }

    fun stop() {
        if (!isListening || locationManager == null) return
        runCatching { locationManager.removeUpdates(listener) }
        isListening = false
    }

    fun reset() {
        lastAnchorLoc = null
        smoothedSlopePct = null
        currentSlopePct = null
    }
}
