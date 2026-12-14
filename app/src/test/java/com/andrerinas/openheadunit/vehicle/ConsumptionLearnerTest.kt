package com.andrerinas.openheadunit.vehicle

import com.andrerinas.openheadunit.vehicle.ConsumptionLearner.Measurement
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln

/** The consumption learning's arithmetic (study of 13 Dec 2026, annex A). */
class ConsumptionLearnerTest {

    private val cap = 45_900

    /** A motorway band: mostly air. */
    private val motorway = doubleArrayOf(0.30, 0.02, 0.62, 0.0, 0.0, 0.01)

    /** A town band: mostly rolling, some heating and the start reserve. */
    private val town = doubleArrayOf(0.55, 0.08, 0.18, 0.12, 0.0, 0.08)

    private fun offsets(s: ConsumptionLearner.State, margin: Double = 0.02) =
        if (s.observing) ConsumptionLearner.TODAY else ConsumptionLearner.offsets(s.theta, margin)

    /** What Maps forecasts with [offsets] for a trip whose true energy is [trueWh] for each part ([h] at the base model). */
    private fun forecast(trueBaseWh: Double, h: DoubleArray, offsets: DoubleArray) =
        trueBaseWh * exp((0 until ConsumptionLearner.N).sumOf { h[it] * offsets[it] })

    @Test fun `the model without the learning is the base with its own 5 percent`() {
        val today = ConsumptionLearner.TODAY
        assertEquals(ln(0.0102 / 0.0097), today[ConsumptionLearner.ROLLING], 1e-6)
        assertEquals(ln(0.445 / 0.424), today[ConsumptionLearner.AIR], 1e-6)
        assertEquals(0.0, today[ConsumptionLearner.COLD] + today[ConsumptionLearner.HEAT] + today[ConsumptionLearner.COOL] + today[ConsumptionLearner.RESERVE], 0.0)
        // The margin goes on every part but the cold one, which scales inside the rolling one.
        val o = ConsumptionLearner.offsets(DoubleArray(6) { 0.1 }, 0.02)
        assertEquals(0.1, o[ConsumptionLearner.COLD], 1e-12)
        assertEquals(0.1 + ln(1.02), o[ConsumptionLearner.AIR], 1e-12)
    }

    @Test fun `Maps' error moves the coefficients it weighs on, 3 percent at most per trip`() {
        val s = ConsumptionLearner.State()
        // The real air drag is 10 % above the base model, all else right: trips with a town and a motorway band.
        val trueK = doubleArrayOf(0.0, 0.0, ln(1.10), 0.0, 0.0, 0.0)
        repeat(80) {
            val o = offsets(s)
            val bands = listOf(town to 6_000.0, motorway to 15_000.0).mapIndexed { i, (h, baseWh) ->
                val real = baseWh * exp((0 until 6).sumOf { h[it] * trueK[it] })
                Measurement(forecast(baseWh, h, o), real, h, if (i == 0) 0 else 2)
            }
            val before = s.theta.copyOf()
            val u = ConsumptionLearner.learn(s, bands, o, cap)
            assertTrue(u.used)
            for (k in 0 until 6) assertTrue("step $k", abs(s.theta[k] - before[k]) <= ConsumptionLearner.STEP + 1e-12)
        }
        assertEquals(80, s.learned)
        // Two kinds of band cannot tell six parts apart, but Maps is now right on both, and the air moved most.
        for (h in listOf(town, motorway)) assertEquals(0.0, (0 until 6).sumOf { h[it] * (s.theta[it] - trueK[it]) }, 0.005)
        assertEquals(1.10, exp(s.theta[ConsumptionLearner.AIR]), 0.03)
        assertTrue((0 until 6).all { it == ConsumptionLearner.AIR || abs(s.theta[it]) < s.theta[ConsumptionLearner.AIR] })
        assertEquals(80, s.informed[ConsumptionLearner.AIR])
        assertEquals(0, s.informed[ConsumptionLearner.COOL])
    }

    @Test fun `observing first, the margin counted out of the error`() {
        val s = ConsumptionLearner.State()
        assertTrue(s.observing)
        // The base model is exact: what Maps got with today's model is 5 % too much, which is not an error to learn.
        repeat(ConsumptionLearner.WARMUP) {
            val o = offsets(s)
            ConsumptionLearner.learn(s, listOf(Measurement(forecast(12_000.0, town, o), 12_000.0, town)), o, cap)
        }
        assertFalse(s.observing)
        for (k in 0 until 6) assertEquals("k$k", 0.0, s.theta[k], 1e-9)
        // Then with the margin sent: still nothing to learn.
        val o = offsets(s)
        ConsumptionLearner.learn(s, listOf(Measurement(forecast(12_000.0, town, o), 12_000.0, town)), o, cap)
        for (k in 0 until 6) assertEquals("k$k", 0.0, s.theta[k], 1e-9)
    }

    @Test fun `an aberrant trip is left out, a doubtful one counts less`() {
        val s = ConsumptionLearner.State()
        val u = ConsumptionLearner.learn(s, listOf(Measurement(10_000.0, 16_000.0, town)), DoubleArray(6), cap)
        assertEquals(listOf(ConsumptionLearner.Fate.OUTLIER), u.fates)
        assertFalse(u.used)
        assertEquals(1, s.rejected)
        assertEquals(0, s.learned)
        assertArrayEquals(DoubleArray(6), s.theta, 0.0)
        val half = ConsumptionLearner.learn(s, listOf(Measurement(10_000.0, 12_500.0, town)), DoubleArray(6), cap)
        assertEquals(listOf(ConsumptionLearner.Fate.HALF), half.fates)
        assertTrue(half.used && half.half)
    }

    @Test fun `bad measurements are left out without touching anything`() {
        val s = ConsumptionLearner.State()
        val bad = listOf(Measurement(0.0, 1_000.0, town), Measurement(1_000.0, -5.0, town), Measurement(Double.NaN, 1_000.0, town),
            Measurement(1_000.0, 1_000.0, DoubleArray(6) { Double.NaN }), Measurement(1_000.0, 1_000.0, DoubleArray(3)))
        val u = ConsumptionLearner.learn(s, bad, DoubleArray(6), cap)
        assertTrue(u.fates.all { it == ConsumptionLearner.Fate.OUTLIER })
        assertArrayEquals(DoubleArray(6), s.theta, 0.0)
    }

    @Test fun `a battery % read whole is a less exact measurement than one to the tenth`() {
        // A trip of 8 % of the battery, as the review worked it out: 0.061 to the tenth, 0.077 whole.
        val realWh = 0.08 * GuidedTrips.CAPACITY_WH
        assertEquals(0.061, kotlin.math.sqrt(ConsumptionLearner.noise(realWh, false, 0.0, GuidedTrips.CAPACITY_WH)), 0.001)
        assertEquals(0.077, kotlin.math.sqrt(ConsumptionLearner.noise(realWh, false, 0.0, GuidedTrips.CAPACITY_WH, precisePercent = false)), 0.001)
        // So the same error moves the corrections less.
        fun moved(precise: Boolean): Double {
            val s = ConsumptionLearner.State()
            ConsumptionLearner.learn(s, listOf(ConsumptionLearner.Measurement(realWh, realWh * 1.05, doubleArrayOf(0.5, 0.0, 0.4, 0.0, 0.0, 0.0))),
                DoubleArray(6), GuidedTrips.CAPACITY_WH, precise)
            return s.theta[ConsumptionLearner.ROLLING]
        }
        assertTrue(moved(false) in 0.0..moved(true))
        assertTrue(moved(false) < moved(true))
    }

    @Test fun `the uncertainty never grows past the start's`() {
        val s = ConsumptionLearner.State()
        repeat(500) { ConsumptionLearner.learn(s, emptyList(), DoubleArray(6), cap) }
        for (k in 0 until 6) assertEquals(ConsumptionLearner.S0[k], s.sigma(k), 1e-9)
    }

    @Test fun `the coefficients stay within their bounds`() {
        val s = ConsumptionLearner.State()
        repeat(400) {
            val o = ConsumptionLearner.offsets(s.theta, 0.0)
            // Always 9 % more than forecast on the motorway: the air term goes up to its bound, never past.
            ConsumptionLearner.learn(s, listOf(Measurement(10_000.0, 10_900.0, motorway, 2)), o, cap)
        }
        for (k in 0 until 6) {
            assertTrue(exp(s.theta[k]) >= ConsumptionLearner.LOW[k] - 1e-9)
            assertTrue(exp(s.theta[k]) <= ConsumptionLearner.HIGH[k] + 1e-9)
        }
    }

    @Test fun `corrections beyond the safety net stop the learning and are not sent`() {
        val s = ConsumptionLearner.State()
        assertFalse(ConsumptionLearner.outsideNet(s.theta))
        // Each coefficient within its own bounds, but together a reference trip 25 % above the base model.
        val high = DoubleArray(6) { ln(ConsumptionLearner.HIGH[it]) }
        assertTrue(ConsumptionLearner.outsideNet(high))
        assertTrue(ConsumptionLearner.outsideNet(doubleArrayOf(ln(0.85), ln(0.5), ln(0.85), 0.0, 0.0, 0.0)))
        assertFalse(ConsumptionLearner.outsideNet(doubleArrayOf(ln(1.2), 0.0, ln(1.2), 0.0, 0.0, 0.0)))
        repeat(ConsumptionLearner.WARMUP) { ConsumptionLearner.learn(s, listOf(Measurement(1e4, 1e4, town)), DoubleArray(6), cap) }
        high.copyInto(s.theta)
        ConsumptionLearner.learn(s, listOf(Measurement(1e4, 1e4, motorway, 2)), ConsumptionLearner.offsets(s.theta, 0.0), cap)
        assertTrue(s.check && s.frozen)
    }

    @Test fun `a new capacity keeps the corrections and reopens their uncertainty`() {
        val s = ConsumptionLearner.State()
        repeat(30) { ConsumptionLearner.learn(s, listOf(Measurement(1e4, 1.05e4, town)), ConsumptionLearner.offsets(s.theta, 0.0), cap) }
        val theta = s.theta.copyOf()
        assertTrue(s.sigma(ConsumptionLearner.ROLLING) < ConsumptionLearner.S0[ConsumptionLearner.ROLLING])
        ConsumptionLearner.reopen(s)
        assertArrayEquals(theta, s.theta, 0.0)
        for (k in 0 until 6) assertEquals(ConsumptionLearner.S0[k], s.sigma(k), 1e-12)
    }
}
