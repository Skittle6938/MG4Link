package com.andrerinas.openheadunit.vehicle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Mg4MapsEnergyModelTest {
    /** The spec table was written for a rolling coefficient of 0.0097; 2.2.8 uses 0.0102. */
    private val R = 0.0102f / 0.0097f


    @Test
    fun `A matches the spec table`() {
        val std = Mg4Variant.STANDARD
        // 25 °C: the table's 20 °C figure, less 4 % for warm tyres since 2.3.1-beta3.
        assertEquals(162f * R * 0.96f, Mg4MapsEnergyModel.a(std, 25f), 1.1f)
        assertEquals(180f * R, Mg4MapsEnergyModel.a(std, 15f), 1.1f)
        assertEquals(226f * R, Mg4MapsEnergyModel.a(std, 5f), 1.1f)
        assertEquals(296f * R, Mg4MapsEnergyModel.a(std, -10f), 1.1f)
        assertEquals(166f * R, Mg4MapsEnergyModel.a(Mg4Variant.LONG_RANGE, null), 1.1f)
        assertEquals(277f * R, Mg4MapsEnergyModel.a(Mg4Variant.EXTENDED_RANGE, 0f), 1.1f)
    }

    @Test
    fun `warm tyres roll more easily, 0,8 percent per degree from 20 to 35`() {
        val std = Mg4Variant.STANDARD
        val at20 = Mg4MapsEnergyModel.a(std, 20f)
        assertEquals(at20, Mg4MapsEnergyModel.a(std, null), 0f)
        assertEquals(at20 * 0.92f, Mg4MapsEnergyModel.a(std, 30f), 0.01f)
        assertEquals(at20 * 0.88f, Mg4MapsEnergyModel.a(std, 35f), 0.01f)
        assertEquals(at20 * 0.88f, Mg4MapsEnergyModel.a(std, 50f), 0.01f)
        assertEquals(1f, Mg4MapsEnergyModel.warmFactor(-10f), 0f)
    }

    @Test
    fun `with the air conditioning off nothing cools, heating stays`() {
        val none = Mg4MapsEnergyModel.TestOverrides()
        val fan = Mg4MapsEnergyModel.build(Mg4Variant.STANDARD, 30f, true, none, acOn = false)
        assertEquals(listOf(-10f to 2_500, 0f to 1_800, 10f to 900, 20f to 400, 30f to 400, 35f to 400), fan.aux)
        val pump = Mg4MapsEnergyModel.build(Mg4Variant.LONG_RANGE, 30f, true, none, acOn = false)
        assertEquals(listOf(-10f to 1_800, 0f to 1_100, 10f to 600, 20f to 400, 30f to 400, 35f to 400), pump.aux)
        // On, or unreadable: the whole table, as before.
        assertEquals(Mg4MapsEnergyModel.AUX_W, Mg4MapsEnergyModel.build(Mg4Variant.STANDARD, 30f, true, none, acOn = true).aux)
        assertEquals(Mg4MapsEnergyModel.AUX_W, Mg4MapsEnergyModel.build(Mg4Variant.STANDARD, 30f, true, none).aux)
        // A test value wins over the car's.
        val forced = Mg4MapsEnergyModel.build(Mg4Variant.STANDARD, 30f, true, Mg4MapsEnergyModel.TestOverrides(acOn = false), acOn = true)
        assertEquals(fan.aux, forced.aux)
    }

    @Test
    fun `around 100 km per h at 30 degrees the model stays above the hot trip of 14`() {
        // #14, 2026-12-09, a 51 kWh car at 29 to 35 °C: 138 Wh/km measured between 90 and 110 km/h
        // (68.8 km at 100.7 km/h on average), where the model gave 169 before the warm tyres.
        val model = Mg4MapsEnergyModel.build(Mg4Variant.STANDARD, 30f, true, Mg4MapsEnergyModel.TestOverrides(), acOn = true)
        val whPerKm = MapsModelTrip.modelWatts(model, 100.7f) / 100.7f
        assertEquals(163.6f, whPerKm, 0.5f)
        assertTrue(whPerKm > 138f)
    }

    @Test
    fun `climate off leaves only the electronics`() {
        val m = Mg4MapsEnergyModel.build(Mg4Variant.STANDARD, 0f, false, Mg4MapsEnergyModel.TestOverrides())
        assertTrue(m.aux.all { it.second == Mg4MapsEnergyModel.ELECTRONICS_W })
        val on = Mg4MapsEnergyModel.build(Mg4Variant.STANDARD, 0f, null, Mg4MapsEnergyModel.TestOverrides())
        assertEquals(Mg4MapsEnergyModel.AUX_W, on.aux)
    }

    @Test
    fun `only versions with a heat pump get its table`() {
        val off = Mg4MapsEnergyModel.TestOverrides()
        assertEquals(Mg4MapsEnergyModel.AUX_W, Mg4MapsEnergyModel.build(Mg4Variant.STANDARD, 0f, true, off).aux)
        assertEquals(Mg4MapsEnergyModel.AUX_W, Mg4MapsEnergyModel.build(Mg4Variant.COMFORT, 0f, true, off).aux)
        assertEquals(Mg4MapsEnergyModel.AUX_HEAT_PUMP_W, Mg4MapsEnergyModel.build(Mg4Variant.LONG_RANGE, 0f, true, off).aux)
        assertEquals(Mg4MapsEnergyModel.AUX_HEAT_PUMP_W, Mg4MapsEnergyModel.build(Mg4Variant.EXTENDED_RANGE, 0f, true, off).aux)
    }

    @Test
    fun `test values replace the live ones`() {
        val t = Mg4MapsEnergyModel.TestOverrides(auxW = 2500, aScale = 2f, cScale = 0.5f, tempC = 20f)
        val m = Mg4MapsEnergyModel.build(Mg4Variant.STANDARD, -5f, false, t)
        assertTrue(m.aux.all { it.second == 2500 })
        assertEquals(2 * Mg4MapsEnergyModel.a(Mg4Variant.STANDARD, 20f), m.a, 0.1f)
        assertEquals(0.2225f, m.c, 0.001f)
        assertEquals(20f, m.tempC!!, 0f)
    }

    @Test
    fun `temperature is held within 3 degrees`() {
        assertEquals(10f, Mg4MapsEnergyModel.heldTemp(10f, 12f)!!, 0f)
        assertEquals(13f, Mg4MapsEnergyModel.heldTemp(10f, 13f)!!, 0f)
        assertEquals(10f, Mg4MapsEnergyModel.heldTemp(10f, null)!!, 0f)
        assertNull(Mg4MapsEnergyModel.heldTemp(null, null))
    }

    @Test
    fun `cold air is denser and brakes more (#19)`() {
        assertEquals(0.445f, Mg4MapsEnergyModel.c(20f), 0.001f)
        assertEquals(0.4776f, Mg4MapsEnergyModel.c(0f), 0.001f)
        assertEquals(0.4303f, Mg4MapsEnergyModel.c(30f), 0.001f)
        assertEquals(0.445f, Mg4MapsEnergyModel.c(null), 0.001f)
    }
}
