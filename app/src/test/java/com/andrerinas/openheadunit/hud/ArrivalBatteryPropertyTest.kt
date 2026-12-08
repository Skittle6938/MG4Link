package com.andrerinas.openheadunit.hud

import com.andrerinas.openheadunit.testing.Property.forAll
import com.andrerinas.openheadunit.testing.anyFloat
import com.andrerinas.openheadunit.testing.doubleIn
import com.andrerinas.openheadunit.testing.floatIn
import com.andrerinas.openheadunit.testing.intIn
import com.andrerinas.openheadunit.testing.longIn
import com.andrerinas.openheadunit.testing.oneOf
import com.andrerinas.openheadunit.testing.orNull
import com.andrerinas.openheadunit.vehicle.Mg4MapsEnergyModel
import com.andrerinas.openheadunit.vehicle.Mg4Variant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * #92 as properties. The drop on the map, MG4Dash's guidance and the preheat each had their own
 * arrival figure, three calculations that disagreed; now one, the model Maps is sent at the trip's
 * average speed. What any figure from it must respect, whatever the trip.
 */
class ArrivalBatteryPropertyTest {

    private data class Trip(
        val currentWh: Int, val capacityWh: Int, val reserveWh: Int,
        val model: Mg4MapsEnergyModel.Model, val meters: Int, val seconds: Long,
    ) {
        fun estimate(currentWh: Int = this.currentWh, reserveWh: Int = this.reserveWh, meters: Int = this.meters, seconds: Long? = this.seconds) =
            ArrivalBattery.estimate(currentWh, capacityWh, reserveWh, model, meters, seconds)
    }

    private fun model(r: Random, tempC: Float? = r.orNull { r.floatIn(-40f, 60f) }) = Mg4MapsEnergyModel.build(
        r.oneOf(Mg4Variant.entries), tempC, r.oneOf(listOf(true, false, null)), Mg4MapsEnergyModel.TestOverrides())

    /** A trip at 1 to 200 km/h on average, up to 5.5 h, with a 30 to 80 kWh battery. */
    private fun trip(r: Random): Trip {
        val capacity = r.intIn(30_000..80_000)
        val seconds = r.longIn(1L..20_000L)
        val meters = (r.doubleIn(1.0, 200.0) / 3.6 * seconds).toInt()
        return Trip(r.intIn(0..capacity), capacity, r.intIn(0..3_500), model(r), meters, seconds)
    }

    @Test fun `a percent, and null only without a capacity, a distance or a time left`() {
        val gen = { r: Random ->
            Trip(r.intIn(-100..80_000), r.intIn(-10..80_000), r.intIn(-100..3_500), model(r), r.intIn(-10..1_000_000), 0L) to
                r.orNull { r.longIn(-10L..20_000L) }
        }
        forAll(gen, cases = 5_000) { (t, seconds) ->
            val expectNull = t.capacityWh <= 0 || t.meters < 0 || t.meters > 0 && (seconds == null || seconds <= 0)
            val result = t.estimate(seconds = seconds)
            if (expectNull) assertNull(result) else assertTrue(result!! in 0..100)
        }
    }

    @Test fun `the battery at the stop is never above what is left now`() {
        forAll(::trip, cases = 5_000) { t ->
            assertTrue(t.estimate()!! <= t.estimate(meters = 0)!!)
        }
    }

    @Test fun `a longer trip at the same speed never leaves more`() {
        forAll({ r -> trip(r) to r.intIn(1..5) }, cases = 5_000) { (t, k) ->
            assertTrue(t.estimate(meters = t.meters * k, seconds = t.seconds * k)!! <= t.estimate()!!)
        }
    }

    @Test fun `more energy now never leaves less, a larger reserve never leaves more`() {
        forAll({ r -> Triple(trip(r), r.intIn(0..3_000), r.intIn(0..1_000)) }, cases = 5_000) { (t, more, extra) ->
            assertTrue(t.estimate()!! <= t.estimate(currentWh = t.currentWh + more)!!)
            assertTrue(t.estimate(reserveWh = t.reserveWh + extra)!! <= t.estimate()!!)
        }
    }

    @Test fun `a time left shorter than at 140 km per h is taken as a glitch and only raises the figure`() {
        val gen = { r: Random ->
            val t = trip(r).copy(meters = r.intIn(1_000..1_000_000))
            val atMax = (t.meters / ArrivalBattery.MAX_SPEED).toLong().coerceAtLeast(2)
            val longer = r.longIn(2L..atMax)
            Triple(t, longer, r.longIn(1L until longer))
        }
        forAll(gen, cases = 5_000) { (t, longer, shorter) ->
            assertTrue(t.estimate(seconds = shorter)!! >= t.estimate(seconds = longer)!!)
        }
    }

    @Test fun `the climate power stays within the table, on each row at its temperature`() {
        forAll({ r -> model(r).aux to r.orNull { if (r.nextInt(10) == 0) r.anyFloat().takeUnless { it.isNaN() } ?: 0f else r.floatIn(-60f, 60f) } }) { (table, temp) ->
            val watts = ArrivalBattery.auxWatts(table, temp)
            assertTrue(watts >= table.minOf { it.second } && watts <= table.maxOf { it.second })
            if (temp == null) assertEquals(ArrivalBattery.auxWatts(table, 20f), watts, 0.0)
            table.firstOrNull { it.first == temp }?.let { assertEquals(it.second.toDouble(), watts, 1e-9) }
            // Between two rows, between their two powers.
            val upper = table.indexOfFirst { temp != null && it.first >= temp }
            if (upper > 0) {
                val (low, high) = table[upper - 1].second to table[upper].second
                assertTrue(watts >= minOf(low, high) - 1e-9 && watts <= maxOf(low, high) + 1e-9)
            }
        }
    }

    @Test fun `whatever temperature the car reads, the figure is a percent and nothing throws`() {
        forAll({ r -> trip(r).copy(model = model(r, r.anyFloat())) }, cases = 5_000) { t ->
            assertTrue(t.estimate()!! in 0..100)
        }
    }
}
