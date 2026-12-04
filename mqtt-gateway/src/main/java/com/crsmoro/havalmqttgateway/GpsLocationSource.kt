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

internal object GpsLocationContract {
    const val KEY = "car.gps.location"
    const val LEGACY_KEY = "haval.gps.location"
    const val ATTRIBUTES_SUFFIX = "/attributes"

    fun attributesTopic(dataTopic: String): String = dataTopic + ATTRIBUTES_SUFFIX
}

internal object GpsLocationPayload {
    private val gson = Gson()

    fun toJson(latitude: Double, longitude: Double, accuracyMeters: Float?): String? {
        if (!latitude.isFinite() || !longitude.isFinite() ||
            latitude !in -90.0..90.0 || longitude !in -180.0..180.0) return null
        val attributes = linkedMapOf<String, Any>(
            "tracking_type" to "position",
            "source_type" to "gps",
            "latitude" to latitude,
            "longitude" to longitude
        )
        if (accuracyMeters != null && accuracyMeters.isFinite() && accuracyMeters >= 0f) {
            attributes["gps_accuracy"] = accuracyMeters
        }
        return gson.toJson(attributes)
    }
}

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
                val payload = GpsLocationPayload.toJson(
                    location.latitude,
                    location.longitude,
                    if (location.hasAccuracy()) location.accuracy else null
                ) ?: return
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
