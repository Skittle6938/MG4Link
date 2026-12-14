package com.andrerinas.openheadunit.vehicle

import com.andrerinas.openheadunit.vehicle.Mg4MapsEnergyModel.Learned
import com.andrerinas.openheadunit.vehicle.Mg4MapsEnergyModel.TestOverrides
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The model sent to Maps with the consumption learning's corrections, against the one sent without. */
class Mg4MapsEnergyModelLearnedTest {

    private val none = TestOverrides()
    private val temps = listOf(null, -20f, -10f, 0f, 5f, 12f, 20f, 25f, 30f, 40f)

    /** Corrections that only put back the +5 % of today's model: the learning's base made today's again. */
    private val asToday = Learned(
        rolling = Mg4MapsEnergyModel.ROLLING / Mg4MapsEnergyModel.ROLLING_BASE,
        air = Mg4MapsEnergyModel.C / Mg4MapsEnergyModel.C_BASE,
    )

    @Test fun `without corrections, the model is today's to the byte`() {
        for (variant in Mg4Variant.entries) for (t in temps) for (climate in listOf(true, false, null)) for (ac in listOf(true, false, null)) {
            assertEquals(Mg4MapsEnergyModel.build(variant, t, climate, none, ac), Mg4MapsEnergyModel.build(variant, t, climate, none, ac, learned = null))
        }
    }

    @Test fun `the base with today's 5 percent put back is today's model`() {
        for (variant in Mg4Variant.entries) for (t in temps) for (climate in listOf(true, false, null)) for (ac in listOf(true, false, null)) {
            val today = Mg4MapsEnergyModel.build(variant, t, climate, none, ac)
            val learned = Mg4MapsEnergyModel.build(variant, t, climate, none, ac, learned = asToday)
            assertEquals(today.a, learned.a, today.a * 1e-5f)
            assertEquals(today.c, learned.c, today.c * 1e-5f)
            assertEquals(today.aux, learned.aux)
            assertEquals(today.tempC, learned.tempC)
            assertEquals(today.climateOn, learned.climateOn)
            assertEquals(today.acOn, learned.acOn)
        }
    }

    @Test fun `each correction scales its own part, the margin all but the electronics`() {
        val base = Mg4MapsEnergyModel.build(Mg4Variant.STANDARD, 0f, true, none, true, learned = Learned())
        val k = Mg4MapsEnergyModel.build(Mg4Variant.STANDARD, 0f, true, none, true,
            learned = Learned(rolling = 1.1f, cold = 1f, air = 1.2f, heat = 1.3f, cool = 0.7f, margin = 0.02f, live = 1.05f))
        assertEquals(base.a * 1.1f * 1.02f, k.a, 0.01f)
        assertEquals(base.c * 1.2f * 1.05f * 1.02f, k.c, 1e-5f)
        for ((row, w) in k.aux) {
            val b = base.aux.first { it.first == row }.second
            val factor = when {
                row < 20f -> 1.3f * 1.02f
                row > 20f -> 0.7f * 1.02f
                else -> 1f
            }
            assertEquals("row $row", Math.round(400 + (b - 400) * factor), w)
        }
        // The cold correction scales only the cold surcharge of the rolling force.
        val surcharge = 1f / Mg4MapsEnergyModel.coldFactor(0f) - 1f
        val cold = Mg4MapsEnergyModel.build(Mg4Variant.STANDARD, 0f, true, none, true, learned = Learned(cold = 0.5f))
        assertEquals(base.a * (1 + 0.5f * surcharge) / (1 + surcharge), cold.a, 0.01f)
        // Above 20 °C there is no surcharge to correct.
        assertEquals(Mg4MapsEnergyModel.build(Mg4Variant.STANDARD, 25f, true, none, true, learned = Learned()).a,
            Mg4MapsEnergyModel.build(Mg4Variant.STANDARD, 25f, true, none, true, learned = Learned(cold = 0.5f)).a, 0f)
    }

    @Test fun `climate off or A-C off leave the electronics alone, corrections or not`() {
        val off = Mg4MapsEnergyModel.build(Mg4Variant.STANDARD, 0f, false, none, true, learned = Learned(heat = 1.5f, margin = 0.05f))
        assertTrue(off.aux.all { it.second == Mg4MapsEnergyModel.ELECTRONICS_W })
        val noAc = Mg4MapsEnergyModel.build(Mg4Variant.STANDARD, 30f, true, none, false, learned = Learned(cool = 1.5f, margin = 0.05f))
        assertTrue(noAc.aux.filter { it.first > 20f }.all { it.second == Mg4MapsEnergyModel.ELECTRONICS_W })
        assertTrue(noAc.aux.filter { it.first < 20f }.all { it.second > Mg4MapsEnergyModel.ELECTRONICS_W })
    }

    @Test fun `test values always win over the corrections`() {
        val test = TestOverrides(aScale = 1.1f, auxW = 900)
        for (t in temps) {
            assertEquals(Mg4MapsEnergyModel.build(Mg4Variant.STANDARD, t, true, test, true),
                Mg4MapsEnergyModel.build(Mg4Variant.STANDARD, t, true, test, true, learned = Learned(rolling = 1.2f, margin = 0.05f)))
        }
    }

    @Test fun `the heating and A-C the learning scales are the table's above the electronics`() {
        assertEquals(1_800f - 400f to 0f, Mg4MapsEnergyModel.climateExtraW(Mg4Variant.STANDARD, 0f, true, null))
        assertEquals(0f to 800f - 400f, Mg4MapsEnergyModel.climateExtraW(Mg4Variant.STANDARD, 30f, true, true))
        assertEquals(0f to 0f, Mg4MapsEnergyModel.climateExtraW(Mg4Variant.STANDARD, 30f, true, false))
        assertEquals(0f to 0f, Mg4MapsEnergyModel.climateExtraW(Mg4Variant.STANDARD, 0f, false, true))
        assertEquals(0f to 0f, Mg4MapsEnergyModel.climateExtraW(Mg4Variant.STANDARD, null, true, true))
        assertEquals(0f to 0f, Mg4MapsEnergyModel.climateExtraW(Mg4Variant.STANDARD, Float.NaN, true, true))
        assertEquals(0f to 0f, Mg4MapsEnergyModel.climateExtraW(Mg4Variant.STANDARD, 20f, true, true))
        // With a heat pump, the heating's own table.
        assertEquals(1_100f - 400f to 0f, Mg4MapsEnergyModel.climateExtraW(Mg4Variant.LONG_RANGE, 0f, true, true))
    }
}
