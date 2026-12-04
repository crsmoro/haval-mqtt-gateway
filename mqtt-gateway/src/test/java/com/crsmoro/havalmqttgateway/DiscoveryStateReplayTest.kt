package com.crsmoro.havalmqttgateway

import org.junit.Assert.*
import org.junit.Test

class DiscoveryStateReplayTest {
    @Test fun delayedAckReplayIsConsumedOnlyForSameCurrentIdentityAndSelection() {
        val replay = DiscoveryStateReplay("car.basic.vin_code", 7L, "1HGCM82633A004352")
        assertTrue(replay.mayConsume(7L, "1HGCM82633A004352", true, true))
        assertFalse(replay.mayConsume(8L, "1HGCM82633A004352", true, true))
        assertFalse(replay.mayConsume(7L, "2HGCM82633A004352", true, true))
        assertFalse(replay.mayConsume(7L, "1HGCM82633A004352", false, true))
        assertFalse(replay.mayConsume(7L, "1HGCM82633A004352", true, false))
        assertFalse(DiscoveryStateReplay("x", 7L, "invalid").mayConsume(7L, "invalid", true, true))
    }

    @Test fun acknowledgedEntityGetsOneOnChangeInitializationWithoutChangingNormalFiltering() {
        val policy = PropertyPublicationPolicy(mapOf("change" to 0L))
        assertTrue(policy.shouldPublish("change", "same", 10L))
        assertFalse("normal unchanged observations remain suppressed", policy.shouldPublish("change", "same", 20L))
        assertTrue("first ACK initialization bypasses the unchanged filter", policy.initializeCached("change", "same", 30L))
        assertFalse("subsequent unchanged observations remain suppressed", policy.shouldPublish("change", "same", 40L))
    }
}
