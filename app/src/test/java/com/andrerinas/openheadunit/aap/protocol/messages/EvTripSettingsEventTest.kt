package com.andrerinas.openheadunit.aap.protocol.messages

import com.andrerinas.openheadunit.aap.protocol.proto.Sensors
import org.junit.Assert.assertEquals
import org.junit.Test

class EvTripSettingsEventTest {
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    @Test fun `the two percentages are fields 1 and 2 of Maps' message, zero is left out`() {
        assertEquals("081e1014", hex(EvTripSettingsEvent.encode(EvTripSettingsEvent.Settings(30, 20))))
        assertEquals("081e", hex(EvTripSettingsEvent.encode(EvTripSettingsEvent.Settings(30, 0))))
    }

    @Test fun `each table pair is a field 4 holding two floats in fields 3 and 4`() {
        // 50.0f = 0x42480000, 48.0f = 0x42400000, little endian.
        assertEquals("220a1d000048422500004042",
            hex(EvTripSettingsEvent.encode(EvTripSettingsEvent.Settings(displayTable = listOf(50f to 48f)))))
    }

    @Test fun `the sensor batch carries it in field 26 wrapped twice, for Android Auto then Maps`() {
        val event = EvTripSettingsEvent(EvTripSettingsEvent.Settings(30, 20))
        assertEquals(Sensors.SensorType.RAW_EV_TRIP_SETTINGS_VALUE, event.sensorType)
        val batch = event.parse(Sensors.SensorBatch.newBuilder()).build()
        assertEquals("0a060a04081e1014", hex(batch.getRawEvTripSettings(0).toByteArray()))
    }
}
