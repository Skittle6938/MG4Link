package com.andrerinas.openheadunit.vehicle

import com.andrerinas.openheadunit.testing.Property.forAll
import com.andrerinas.openheadunit.testing.doubleIn
import com.andrerinas.openheadunit.testing.floatIn
import com.andrerinas.openheadunit.testing.intIn
import com.andrerinas.openheadunit.testing.longIn
import com.andrerinas.openheadunit.testing.oneOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * #94 as properties: MG4Link averaged its capacity measurements while MG4 Dash took their median, so
 * the two apps showed two states of health for one car; then MG4 Dash's reset had to be followed.
 */
class BatteryCapacityPropertyTest {

    private fun median(samples: List<Pair<Float, Double>>) = BatteryCapacityMeter.weightedMedian(samples)

    /** Capacities from 40 to 70 kWh, a few of them equal, over drops of 15 to 60 %. */
    private fun samples(r: Random, min: Int = 1): List<Pair<Float, Double>> {
        val values = List(4) { r.floatIn(40f, 70f) }
        return List(r.intIn(min..30)) {
            (if (r.nextInt(4) == 0) r.oneOf(values) else r.floatIn(40f, 70f)) to r.doubleIn(15.0, 60.0)
        }
    }

    @Test fun `the result is a weighted median - at most half of the drop below it, at most half above`() {
        forAll({ samples(it) }, cases = 5_000) { list ->
            val m = median(list)!!
            val total = list.sumOf { it.second }
            val slack = total * 1e-12
            assertTrue(list.filter { it.first < m }.sumOf { it.second } <= total / 2 + slack)
            assertTrue(list.filter { it.first > m }.sumOf { it.second } <= total / 2 + slack)
        }
    }

    @Test fun `the result is one of the measurements, or halfway between two neighbours`() {
        forAll({ samples(it) }, cases = 5_000) { list ->
            val m = median(list)!!
            val values = list.map { it.first }.distinct().sorted()
            assertTrue(m in values || values.zipWithNext().any { (a, b) -> m == (a + b) / 2f })
        }
    }

    @Test fun `the order the measurements were taken in does not matter`() {
        forAll({ r -> samples(r) to r.nextLong() }, cases = 3_000) { (list, seed) ->
            assertEquals(median(list), median(list.shuffled(Random(seed))))
        }
    }

    @Test fun `one measurement far off, with less than half the drop, stays out of the result`() {
        forAll({ r -> Triple(samples(r), r.nextBoolean(), r.doubleIn(0.0, 0.99)) }, cases = 5_000) { (list, high, share) ->
            val weight = list.sumOf { it.second } * share
            val m = median(list + ((if (high) 1_000f else 0.5f) to weight))!!
            assertTrue(m >= list.minOf { it.first } && m <= list.maxOf { it.first })
        }
    }

    @Test fun `measurements with no drop or no number are left out`() {
        forAll({ r -> samples(r) to List(r.intIn(1..5)) { r.oneOf(listOf(Float.NaN, Float.POSITIVE_INFINITY, 50f)) to r.oneOf(listOf(0.0, -15.0, 20.0)) } }, cases = 3_000) { (list, junk) ->
            val ignored = junk.filter { !it.first.isFinite() || it.second <= 0.0 }
            assertEquals(median(list), median(list + ignored))
            assertNull(median(ignored))
        }
    }

    /** MG4 Dash's rule (its BatteryCapacity.weightedMedian on 8 Dec 2026), with whole % drops. */
    private fun mg4Dash(list: List<Pair<Float, Int>>): Float? {
        val s = list.filter { it.second > 0 }.sortedBy { it.first }
        val total = s.sumOf { it.second }
        if (total == 0) return null
        var acc = 0
        for ((i, x) in s.withIndex()) {
            acc += x.second
            if (acc * 2 == total && i + 1 < s.size) return (x.first + s[i + 1].first) / 2f
            if (acc * 2 > total) return x.first
        }
        return s.last().first
    }

    @Test fun `from the same measurements, MG4Link and MG4 Dash give the same capacity`() {
        forAll({ r -> List(r.intIn(0..30)) { r.floatIn(40f, 70f).let { v -> if (r.nextInt(3) == 0) 55f else v } to r.intIn(0..60) } }, cases = 5_000) { list ->
            assertEquals(mg4Dash(list), median(list.map { it.first to it.second.toDouble() }))
        }
    }

    @Test fun `a reset of MG4 Dash is seen only when every sample left is newer than the newest seen`() {
        forAll({ r -> r.longIn(0L..100L) to List(r.intIn(0..6)) { r.longIn(1L..120L) } }, cases = 5_000) { (seen, times) ->
            val reset = BatteryCapacityMeter.dashWasReset(seen, times)
            assertEquals(seen > 0 && times.all { it > seen }, reset)
            assertEquals(reset, BatteryCapacityMeter.dashWasReset(seen, times.shuffled(Random(seen))))
            // An older copy of the list, read late, is never a reset.
            if (seen > 0) assertTrue(!BatteryCapacityMeter.dashWasReset(seen, times + seen))
        }
    }
}
