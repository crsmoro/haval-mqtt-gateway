package com.crsmoro.havalmqttgateway

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import androidx.core.content.ContextCompat
import com.google.gson.Gson

/** Read-only Android GPS source. Requires explicit foreground location permission. */
internal class GpsLocationSource(
    context: Context,
    private val onLocation: (String, Long) -> Unit
) : AutoCloseable {
    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private var listener: LocationListener? = null

    @Suppress("MissingPermission")
    fun start(): Boolean {
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return false
        if (listener != null) return true
        val callback = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                if (!location.latitude.isFinite() || !location.longitude.isFinite() ||
                    location.latitude !in -90.0..90.0 || location.longitude !in -180.0..180.0) return
                val attributes = linkedMapOf<String, Any>(
                    "tracking_type" to "position",
                    "latitude" to location.latitude,
                    "longitude" to location.longitude
                )
                if (location.hasAccuracy() && location.accuracy.isFinite() && location.accuracy >= 0f) {
                    attributes["gps_accuracy"] = location.accuracy
                }
                val payload = Gson().toJson(attributes)
                onLocation(payload, location.time)
            }
            @Deprecated("Deprecated by Android")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
            override fun onProviderEnabled(provider: String) = Unit
            override fun onProviderDisabled(provider: String) = Unit
        }
        return try {
            manager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 10_000L, 10f, callback)
            listener = callback
            true
        } catch (_: SecurityException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    override fun close() {
        listener?.let { runCatching { manager.removeUpdates(it) } }
        listener = null
    }
}
