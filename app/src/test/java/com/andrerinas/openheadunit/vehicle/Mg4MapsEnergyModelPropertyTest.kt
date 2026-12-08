package com.andrerinas.openheadunit.vehicle

import com.andrerinas.openheadunit.testing.Property.forAll
import com.andrerinas.openheadunit.testing.anyFloat
import com.andrerinas.openheadunit.testing.floatIn
import com.andrerinas.openheadunit.testing.oneOf
import com.andrerinas.openheadunit.testing.orNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * The consumption model Maps is sent (#14, #19), as properties: what Google's servers get must be a
 * car that resists moving, more in the cold, with a climate table they can interpolate, and a
 * temperature that does not make Maps re-route at every reading.
 */
class Mg4MapsEnergyModelPropertyTest {

    private val none = Mg4MapsEnergyModel.TestOverrides()

    @Test fun `whatever the car reads, the model is finite and positive, its table in rising temperatures`() {
        forAll({ r -> Triple(r.oneOf(Mg4Variant.entries), r.orNull { r.anyFloat() }, r.oneOf(listOf(true, false, null))) }, cases = 5_000) { (variant, temp, climate) ->
            val model = Mg4MapsEnergyModel.build(variant, temp, climate, none)
            assertTrue(model.a.isFinite() && model.a > 0f)
            assertTrue(model.c.isFinite() && model.c > 0f)
            assertTrue(model.tempC == null || !model.tempC!!.isNaN())
            assertTrue(model.aux.zipWithNext().all { (a, b) -> a.first < b.first })
            assertTrue(model.aux.all { it.second > 0 })
        }
    }

    @Test fun `colder is never cheaper`() {
        forAll({ r -> Triple(r.oneOf(Mg4Variant.entries), r.floatIn(-40f, 60f), r.floatIn(-40f, 60f)) }, cases = 5_000) { (variant, x, y) ->
            val (cold, warm) = minOf(x, y) to maxOf(x, y)
            assertTrue(Mg4MapsEnergyModel.a(variant, cold) >= Mg4MapsEnergyModel.a(variant, warm))
            assertTrue(Mg4MapsEnergyModel.c(cold) >= Mg4MapsEnergyModel.c(warm))
        }
    }

    @Test fun `the temperature sent follows the car's within 3 degrees and moves only when it has to`() {
        forAll({ r -> List(r.nextInt(60) + 1) { r.orNull(5) { r.floatIn(-40f, 60f) } } }, cases = 3_000) { readings ->
            var held: Float? = null
            for (live in readings) {
                val sent = Mg4MapsEnergyModel.heldTemp(held, live)
                if (live == null) assertTrue(sent == held)
                else {
                    assertTrue(sent == held || sent == live)
                    assertTrue(abs(sent!! - live) < Mg4MapsEnergyModel.TEMP_HYSTERESIS_C)
                    if (sent != held) assertTrue(held == null || abs(live - held) >= Mg4MapsEnergyModel.TEMP_HYSTERESIS_C)
                }
                held = sent
            }
        }
    }
}
