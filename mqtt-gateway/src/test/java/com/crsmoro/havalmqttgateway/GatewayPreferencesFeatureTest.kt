package com.crsmoro.havalmqttgateway

import org.junit.Assert.*
import org.junit.Test

class GatewayPreferencesFeatureTest {
    @Test fun tunnelIsNotAConfigurableTransport() {
        val property = GatewayConfig::class.java.methods.firstOrNull { it.name == "getLocalTcpTunnel" }
        assertNull("GatewayConfig must not expose a tunnel option", property)
    }
    @Test fun discoveryIsAnExplicitOptionDisabledForExistingConfigurations() {
        val config = GatewayConfig(true, false, "tcp://localhost:1883", "", "gwm")
        val property = GatewayConfig::class.java.methods.firstOrNull { it.name == "getPublishHomeAssistant" }
        assertNotNull("GatewayConfig must expose the Home Assistant option", property)
        assertEquals(false, property!!.invoke(config))
    }
}
