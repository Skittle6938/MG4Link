package com.andrerinas.openheadunit.aap

import com.andrerinas.openheadunit.aap.protocol.proto.Sensors
import com.google.protobuf.UnknownFieldSet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #75: the car's speed, gear and parking brake for the phone. */
class VehicleSensorsTest {

    @Test fun `speed goes in metres per second times a thousand`() {
        assertEquals(10_000, VehicleSensors.speedE3(36f))
        assertEquals(0, VehicleSensors.speedE3(-5f))
    }

    @Test fun `P means the parking brake is on`() {
        assertEquals(Sensors.SensorBatch.GearData.GEAR.PARK, VehicleSensors.gearFor(1))
        assertNull(VehicleSensors.gearFor(7))
        val inPark = VehicleSensors.batch(0f, 1, sendSpeed = false, sendGear = true)!!
        assertTrue(inPark.getParkingbrakeData(0).isEngaged)
        assertEquals(Sensors.SensorBatch.GearData.GEAR.PARK, inPark.getGearData(0).gear)
        val driving = VehicleSensors.batch(50f, 9, sendSpeed = true, sendGear = true)!!
        assertFalse(driving.getParkingbrakeData(0).isEngaged)
        assertEquals(0, driving.gearDataCount)
        assertEquals(1, driving.speedDataCount)
    }

    @Test fun `raw gears 1 to 4 are P, R, N and D`() {
        val prnd = listOf(Sensors.SensorBatch.GearData.GEAR.PARK, Sensors.SensorBatch.GearData.GEAR.REVERSE,
            Sensors.SensorBatch.GearData.GEAR.NEUTRAL, Sensors.SensorBatch.GearData.GEAR.DRIVE)
        assertEquals(prnd, (1..4).map { VehicleSensors.gearFor(it) })
        assertNull(VehicleSensors.gearFor(0))
        val reverse = VehicleSensors.batch(0f, 2, sendSpeed = false, sendGear = true)!!
        assertEquals(Sensors.SensorBatch.GearData.GEAR.REVERSE, reverse.getGearData(0).gear)
        assertFalse(reverse.getParkingbrakeData(0).isEngaged)
    }

    @Test fun `speed while moving or when it changes, gear when it changes`() {
        assertTrue(VehicleSensors.plan(50f, 50f, 3, 3).speed)
        assertFalse(VehicleSensors.plan(0f, 0f, 1, 1).speed)
        assertTrue(VehicleSensors.plan(0f, 30f, 1, 1).speed)
        assertFalse(VehicleSensors.plan(0f, 0f, 1, 1).gear)
        assertTrue(VehicleSensors.plan(0f, 0f, 3, 1).gear)
        assertNull(VehicleSensors.batch(null, null, sendSpeed = true, sendGear = true))
    }

    /**
     * The standard fuel sensor, which apps read through the Car App Library. Units as in Google's
     * receiver library (fuelRemainingPercent, rangeKm) and the Desktop Head Unit's commands.
     */
    @Test fun `the battery goes in per cent and the range in kilometres, with no low-fuel warning`() {
        val batch = VehicleSensors.energyBatch(VehicleSensors.energy(42.6, 124)!!)
        // Read back on the wire, by the Android Auto protocol's field numbers, not by our .proto's names.
        val wire = UnknownFieldSet.parseFrom(batch.toByteArray())
        assertEquals(setOf(6), wire.asMap().keys)
        val fuel = UnknownFieldSet.parseFrom(wire.getField(6).lengthDelimitedList.single())
        assertEquals(listOf(43L), fuel.getField(1).varintList)
        assertEquals(listOf(124L), fuel.getField(2).varintList)
        assertFalse(fuel.hasField(3))
    }

    @Test fun `the level is rounded and kept between 0 and 100, a reading that is no figure gives nothing`() {
        assertEquals(VehicleSensors.Energy(100, 350), VehicleSensors.energy(100.4, 350))
        assertEquals(VehicleSensors.Energy(100, 350), VehicleSensors.energy(103.0, 350))
        assertEquals(VehicleSensors.Energy(50, 1), VehicleSensors.energy(49.5, 1))
        assertEquals(VehicleSensors.Energy(49, 1), VehicleSensors.energy(49.4, 1))
        assertEquals(VehicleSensors.Energy(0, 0), VehicleSensors.energy(-2.0, -5))
        assertNull(VehicleSensors.energy(Double.NaN, 100))
    }

    @Test fun `a new battery figure goes at once, the same one every half minute`() {
        val energy = VehicleSensors.Energy(43, 124)
        assertTrue(VehicleSensors.energyDue(energy, null, 0))
        assertFalse(VehicleSensors.energyDue(energy, energy, 29_999))
        assertTrue(VehicleSensors.energyDue(energy, energy, 30_000))
        assertTrue(VehicleSensors.energyDue(energy, energy.copy(percent = 44), 1_000))
        assertTrue(VehicleSensors.energyDue(energy, energy.copy(rangeKm = 125), 1_000))
    }

    /** The odometer, which apps read as the car's mileage through the Car App Library. */
    @Test fun `the odometer goes in tenths of a kilometre, field 1 of sensor 5's data`() {
        val batch = VehicleSensors.odometerBatch(VehicleSensors.odometerTenths(12_345.67)!!)
        val wire = UnknownFieldSet.parseFrom(batch.toByteArray())
        assertEquals(setOf(5), wire.asMap().keys)
        val odometer = UnknownFieldSet.parseFrom(wire.getField(5).lengthDelimitedList.single())
        assertEquals(listOf(123_457L), odometer.getField(1).varintList)
        assertFalse(odometer.hasField(2))
    }

    @Test fun `an odometer that is no figure gives nothing, a new tenth goes at once`() {
        assertNull(VehicleSensors.odometerTenths(null))
        assertNull(VehicleSensors.odometerTenths(Double.NaN))
        assertNull(VehicleSensors.odometerTenths(-1.0))
        assertEquals(0, VehicleSensors.odometerTenths(0.0))
        assertTrue(VehicleSensors.odometerDue(10, null, 0))
        assertFalse(VehicleSensors.odometerDue(10, 10, 29_999))
        assertTrue(VehicleSensors.odometerDue(10, 10, 30_000))
        assertTrue(VehicleSensors.odometerDue(11, 10, 1_000))
    }
}
