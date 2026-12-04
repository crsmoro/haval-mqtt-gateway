package com.crsmoro.havalmqttgateway

import android.content.Context
import android.content.SharedPreferences

/** Separate opt-in property publication preferences; null means legacy/default behavior. */
internal class PropertyPublicationSettingsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    fun load(): Map<String, Long>? = PropertyPublicationSettingsCodec.decode(
        if (prefs.contains(KEY_SETTINGS)) prefs.getStringSet(KEY_SETTINGS, emptySet()) else null,
        allowedKeys
    )

    /** Listener is retained strongly until the returned handle is closed. */
    internal fun registerListener(onChanged: () -> Unit): AutoCloseable {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == KEY_SETTINGS) onChanged()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return AutoCloseable { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    fun save(settings: Map<String, Long>) {
        val clean = PropertyPublicationSettingsCodec.sanitize(settings, allowedKeys)
        DiscoveryDispatchGate.change {
            check(prefs.edit().putStringSet(KEY_SETTINGS, clean.map { "${it.key}=${it.value}" }.toSet()).commit())
        }
    }

    companion object {
        private const val PREFERENCES = "mqtt_property_publication"
        private const val KEY_SETTINGS = "property_intervals_ms"
        internal val allowedKeys: Set<String> by lazy {
            (IndependentVehicleState.keys + "haval.power.ice" + "haval.power.flow" + GpsLocationContract.KEY).toSet()
        }
    }
}

/** Pure storage codec. Zero means publish on change; positive values are periodic intervals. */
internal object PropertyPublicationSettingsCodec {
    val INTERVAL_OPTIONS_MS = listOf(1_000L, 5_000L, 10_000L, 30_000L, 60_000L)
    fun isValidInterval(value: Long): Boolean = value == 0L || value in INTERVAL_OPTIONS_MS

    fun disableAll(settings: MutableMap<String, Long>) = settings.clear()

    fun encode(settings: Map<String, Long>, allowed: Set<String>): Set<String> =
        sanitize(settings, allowed).map { "${it.key}=${it.value}" }.toSet()

    fun decode(raw: Set<String>?, allowed: Set<String>): Map<String, Long>? {
        if (raw == null) return null
        val values = linkedMapOf<String, Long>()
        for (entry in raw) {
            val split = entry.lastIndexOf('=')
            if (split <= 0) continue
            val key = entry.substring(0, split)
            val interval = entry.substring(split + 1).toLongOrNull() ?: continue
            if (key in allowed && isValidInterval(interval)) values[key] = interval
        }
        return values
    }

    fun sanitize(settings: Map<String, Long>, allowed: Set<String>): Map<String, Long> = settings
        .filter { (key, interval) -> key in allowed && isValidInterval(interval) }
        .toSortedMap()
}
