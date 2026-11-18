package com.crsmoro.havalmqttgateway

import org.junit.Assert.*
import org.junit.Test

class WssTransportPolicyTest {
    @Test fun oldTunnelConfigurationIsNotAutoStartedUntilReviewed() {
        val method = MqttTransportPolicy::class.java.methods.firstOrNull { it.name == "enabledAfterTunnelMigration" }
        assertNotNull(method)
        fun enabled(saved: Boolean, legacyTunnel: Boolean) = method!!.invoke(MqttTransportPolicy, saved, legacyTunnel) as Boolean
        assertFalse(enabled(true, true))
        assertTrue(enabled(true, false))
        assertFalse(enabled(false, false))
    }

    @Test fun uriValidationSupportsDirectWssPathAndExistingTransports() {
        val method = MqttTransportPolicy::class.java.methods.firstOrNull { it.name == "validBrokerUri" }
        assertNotNull("shared URI validator must accept WSS", method)
        fun valid(uri: String) = method!!.invoke(MqttTransportPolicy, uri) as Boolean
        assertTrue(valid("wss://mosquitto.morohome.eu.org:8883/mqtt"))
        assertTrue(valid("ssl://example.org:8883"))
        assertTrue(valid("tcp://example.org:1883"))
        assertFalse(valid("ssl://example.org/mqtt"))
        assertFalse(valid("wss://user:secret@example.org/mqtt"))
        assertFalse(valid("wss://example.org:99999/mqtt"))
    }

    @Test fun plainWebSocketRejectsCredentialsLikePlainTcp() {
        assertTrue(MqttTransportPolicy.credentialsRequireTls("ws://example.org/mqtt", "user", false))
        assertFalse(MqttTransportPolicy.credentialsRequireTls("wss://example.org/mqtt", "user", false))
    }
}
