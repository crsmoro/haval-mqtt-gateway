package com.crsmoro.havalmqttgateway

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Test

class GpsLocationPayloadTest {
    @Test
    fun serializesRealGpsAttributesDirectlyWithoutTelemetryEnvelope() {
        val json = JsonParser.parseString(GpsLocationPayload.toJson(-26.274366, -48.873155, 60f)!!).asJsonObject
        assertEquals(5, json.size())
        assertEquals("position", json.get("tracking_type").asString)
        assertEquals("gps", json.get("source_type").asString)
        assertEquals(-26.274366, json.get("latitude").asDouble, 0.0000001)
        assertEquals(-48.873155, json.get("longitude").asDouble, 0.0000001)
        assertEquals(60.0, json.get("gps_accuracy").asDouble, 0.0)
        assertFalse(json.has("raw_value"))
        assertFalse(json.has("observed_at"))
    }

    @Test
    fun rejectsInvalidCoordinatesAndOmitsUnavailableAccuracy() {
        assertNull(GpsLocationPayload.toJson(Double.NaN, -48.0, 1f))
        assertNull(GpsLocationPayload.toJson(-26.0, 181.0, 1f))
        val json = JsonParser.parseString(GpsLocationPayload.toJson(-26.0, -48.0, null)!!).asJsonObject
        assertNotNull(json.get("latitude"))
        assertFalse(json.has("gps_accuracy"))
    }
}
