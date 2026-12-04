package com.crsmoro.havalmqttgateway

/** Captures discovery context so delayed state initialization cannot cross identity/session changes. */
internal data class DiscoveryStateReplay(val key: String, val epoch: Long, val vin: String) {
    fun mayConsume(currentEpoch: Long, currentVin: String?, discoveryEnabled: Boolean, keyEnabled: Boolean): Boolean =
        epoch == currentEpoch && vin == currentVin && discoveryEnabled && keyEnabled && VehicleTopicIdentity.isValidVin(vin)
}
