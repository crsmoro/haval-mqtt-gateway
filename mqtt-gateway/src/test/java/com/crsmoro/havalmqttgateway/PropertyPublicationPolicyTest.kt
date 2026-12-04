package com.crsmoro.havalmqttgateway

import org.junit.Assert.*
import org.junit.Test

class PropertyPublicationPolicyTest {
    @Test fun legacyPublishesAllAndExplicitEmptyPublishesNone() {
        assertTrue(PropertyPublicationPolicy(null).isEnabled("x"))
        assertFalse(PropertyPublicationPolicy(emptyMap()).isEnabled("x"))
    }

    @Test fun intervalsAreIndependentAndOnChangeDoesNotRepeatUnchangedValue() {
        val policy = PropertyPublicationPolicy(mapOf("fast" to 5_000L, "change" to 0L))
        assertTrue(policy.shouldPublish("fast", "1", 100))
        assertFalse(policy.shouldPublish("fast", "2", 1_000))
        assertTrue(policy.shouldPublish("fast", "2", 5_100))
        assertTrue(policy.shouldPublish("change", "a", 100))
        assertNull(policy.dueAt("change"))
        assertFalse(policy.shouldPublish("change", "a", 200))
        assertTrue(policy.shouldPublish("change", "b", 200))
    }
    @Test fun enablingCachedPropertyReturnsInitialValueOnlyWhenEligibilityChanges() {
        val policy = PropertyPublicationPolicy(mapOf("x" to 0L))
        policy.observe("x", "cached")
        assertEquals(mapOf("x" to "cached"), policy.replace(mapOf("x" to 100L)))

        val legacyPolicy = PropertyPublicationPolicy(null)
        legacyPolicy.observe("x", "cached")
        assertEquals(mapOf("x" to "cached"), legacyPolicy.replace(mapOf("x" to 100L)))
        legacyPolicy.replace(emptyMap())
        assertEquals(mapOf("x" to "cached"), legacyPolicy.replace(null))
    }

    @Test fun homeAssistantInitializationPublishesUnchangedOnChangeButRespectsOptOutAndIntervals() {
        val policy = PropertyPublicationPolicy(mapOf("change" to 0L, "slow" to 100L))
        assertTrue(policy.shouldPublish("change", "same", 10))
        assertFalse(policy.shouldPublish("change", "same", 20))
        assertTrue(policy.initializeCached("change", "same", 30))
        assertFalse(policy.initializeCached("missing", "same", 30))
        assertTrue(policy.shouldPublish("slow", "old", 100))
        assertFalse(policy.initializeCached("slow", "new", 150))
        assertTrue(policy.initializeCached("slow", "new", 200))
    }

    @Test fun legacyToPeriodicAllowsFirstPublishAndReenableUnchangedIsSent() {
        val policy = PropertyPublicationPolicy(null)
        policy.observe("x", "same")
        assertTrue(policy.shouldPublish("x", "same", 10))
        policy.replace(mapOf("x" to 100L))
        assertTrue("first periodic publication has no prior interval", policy.shouldPublish("x", "same", 20))
        policy.replace(emptyMap())
        policy.replace(mapOf("x" to 100L))
        assertTrue("reenabling should replay unchanged cached value", policy.shouldPublish("x", "same", 30))
    }

    @Test fun latestObservationSurvivesThrottleAndCanBePublishedAtDeadline() {
        val policy = PropertyPublicationPolicy(mapOf("x" to 100L))
        assertTrue(policy.shouldPublish("x", "old", 10))
        policy.observe("x", "new")
        assertFalse(policy.shouldPublish("x", "new", 50))
        assertEquals(110L, policy.dueAt("x"))
        assertEquals("new", policy.latest("x"))
        assertTrue(policy.shouldPublish("x", policy.latest("x")!!, 110))
    }
}

