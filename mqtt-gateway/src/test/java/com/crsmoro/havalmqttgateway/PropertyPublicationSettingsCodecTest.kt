package com.crsmoro.havalmqttgateway

import org.junit.Assert.*
import org.junit.Test

class PropertyPublicationSettingsCodecTest {
    private val allowed = setOf("car.basic.vehicle_speed", GpsLocationContract.KEY)

    @Test fun absentIsLegacyButEmptyIsExplicitDisableAll() {
        assertNull(PropertyPublicationSettingsCodec.decode(null, allowed))
        assertEquals(emptyMap<String, Long>(), PropertyPublicationSettingsCodec.decode(emptySet(), allowed))
    }

    @Test fun decodeSanitizesUnknownMalformedAndOutOfRangeEntries() {
        assertEquals(mapOf("car.basic.vehicle_speed" to 0L), PropertyPublicationSettingsCodec.decode(
            setOf("car.basic.vehicle_speed=0", "no.such.key=5000", "car.basic.vehicle_speed=-1", "broken", "car.gps.location=999999999"), allowed
        ))
    }

    @Test fun disablingAllClearsEveryDraftAndEncodesAnExplicitEmptyOptOut() {
        val draft = mutableMapOf("car.basic.vehicle_speed" to 0L, GpsLocationContract.KEY to 5_000L)

        PropertyPublicationSettingsCodec.disableAll(draft)

        assertTrue(draft.isEmpty())
        assertEquals(emptyMap<String, Long>(), PropertyPublicationSettingsCodec.decode(
            PropertyPublicationSettingsCodec.encode(draft, allowed), allowed
        ))
        assertFalse(PropertyPublicationPolicy(PropertyPublicationSettingsCodec.decode(
            PropertyPublicationSettingsCodec.encode(draft, allowed), allowed
        )).isEnabled("car.basic.vehicle_speed"))
    }

    @Test fun intervalsMustBeOneOfValidatedChoices() {
        assertTrue(PropertyPublicationSettingsCodec.isValidInterval(0L))
        assertTrue(PropertyPublicationSettingsCodec.isValidInterval(5_000L))
        assertFalse(PropertyPublicationSettingsCodec.isValidInterval(1L))
    }
}
