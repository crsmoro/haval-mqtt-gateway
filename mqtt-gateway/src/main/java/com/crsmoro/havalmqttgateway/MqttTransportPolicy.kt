package com.crsmoro.havalmqttgateway

/** Prevents MQTT usernames/passwords from being sent over unencrypted TCP. */
internal object MqttTransportPolicy {
    fun enabledAfterTunnelMigration(saved: Boolean, legacyTunnel: Boolean): Boolean = saved && !legacyTunnel
    fun validBrokerUri(value: String): Boolean {
        val uri = runCatching { java.net.URI(value) }.getOrNull() ?: return false
        if (uri.scheme !in setOf("tcp", "ssl", "wss") || uri.host.isNullOrBlank() ||
            uri.userInfo != null || uri.query != null || uri.fragment != null ||
            (uri.port != -1 && uri.port !in 1..65535)) return false
        return uri.scheme == "wss" || uri.path.isNullOrEmpty()
    }
    fun credentialsRequireTls(brokerUri: String, username: String, hasPassword: Boolean): Boolean =
        brokerUri.substringBefore("://").lowercase() in setOf("tcp", "ws") &&
            (username.isNotBlank() || hasPassword)
}
