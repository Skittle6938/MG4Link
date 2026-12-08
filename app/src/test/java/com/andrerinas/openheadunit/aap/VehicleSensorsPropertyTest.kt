package com.andrerinas.openheadunit.aap

import com.andrerinas.openheadunit.testing.Property.forAll
import com.andrerinas.openheadunit.testing.anyFloat
import com.andrerinas.openheadunit.testing.floatIn
import com.andrerinas.openheadunit.testing.intIn
import com.google.protobuf.UnknownFieldSet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #75 as properties: the car's speed reached the phone 1000 times too high (sent as m/s × 10^6 in a
 * field the phone reads as m/s × 1000) and Maps lost the position. Read back from the bytes by the
 * protocol's field numbers (SensorBatch 3 speed, 7 parking brake, 8 gear), not by our names.
 */
class VehicleSensorsPropertyTest {

    private fun wire(kmh: Float?, gear: Int?): UnknownFieldSet =
        UnknownFieldSet.parseFrom(VehicleSensors.batch(kmh, gear, sendSpeed = kmh != null, sendGear = gear != null)!!.toByteArray())

    private fun field(batch: UnknownFieldSet, number: Int): UnknownFieldSet? =
        batch.getField(number).lengthDelimitedList.singleOrNull()?.let { UnknownFieldSet.parseFrom(it) }

    @Test fun `any speed up to 300 km per h reaches the phone in mm per second, within 1`() {
        forAll({ it.floatIn(0f, 300f) }) { kmh ->
            val mmPerS = field(wire(kmh, null), 3)!!.getField(1).varintList.single().toInt()
            assertEquals(kmh / 3.6 * 1000, mmPerS.toDouble(), 1.0)
        }
    }

    @Test fun `a faster car never sends a lower speed`() {
        forAll({ it.floatIn(0f, 300f) to it.floatIn(0f, 300f) }) { (a, b) ->
            assertTrue(VehicleSensors.speedE3(minOf(a, b)) <= VehicleSensors.speedE3(maxOf(a, b)))
        }
    }

    @Test fun `whatever the car reads, the speed sent stays between 0 and 300 km per h`() {
        forAll({ it.anyFloat() }) { kmh ->
            assertTrue(VehicleSensors.speedE3(kmh) in 0..83_334)
        }
    }

    @Test fun `only raw gears 1 to 4 are sent, and the parking brake is on in P only`() {
        forAll({ if (it.nextBoolean()) it.intIn(-3..8) else it.nextInt() }) { raw ->
            val batch = wire(null, raw)
            assertEquals(raw == VehicleSensors.RAW_PARK, field(batch, 7)!!.getField(1).varintList.single() == 1L)
            assertEquals(raw in 1..4, field(batch, 8) != null)
            assertEquals(raw in 1..4, VehicleSensors.gearFor(raw) != null)
        }
    }
}
