package com.andrerinas.openheadunit.vehicle

import com.andrerinas.openheadunit.testing.Property.forAll
import com.andrerinas.openheadunit.testing.doubleIn
import com.andrerinas.openheadunit.testing.intIn
import com.andrerinas.openheadunit.testing.oneOf
import com.andrerinas.openheadunit.vehicle.ConsumptionLearner.Measurement
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.util.Random
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * The consumption learning as properties: whatever trips come, with zero, negative, huge or NaN
 * figures, the corrections stay finite and within their bounds, move 3 % at most per trip, their
 * uncertainty stays a valid one, and the state reads back as it was.
 */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [33])
class ConsumptionLearnerPropertyTest {

    private val awkward = listOf(0.0, -1.0, -1e9, 1e-12, 1e12, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)

    private fun Random.value(from: Double, to: Double): Double = if (nextInt(12) == 0) oneOf(awkward) else doubleIn(from, to)

    private fun Random.shares(): DoubleArray {
        if (nextInt(15) == 0) return DoubleArray(intIn(0..8)) { value(0.0, 1.0) }
        val raw = DoubleArray(ConsumptionLearner.N) { if (nextInt(3) == 0) 0.0 else nextDouble() }
        val sum = raw.sum().takeIf { it > 0 } ?: 1.0
        return DoubleArray(ConsumptionLearner.N) { if (nextInt(40) == 0) value(-1.0, 2.0) else raw[it] / sum }
    }

    private fun Random.trip(): List<Measurement> = List(intIn(0..3)) {
        val predicted = value(500.0, 40_000.0)
        Measurement(predicted, if (nextInt(10) == 0) value(0.0, 50_000.0) else predicted * doubleIn(0.7, 1.4), shares(), intIn(-1..2))
    }

    @Test fun `any run of trips keeps the corrections finite, bounded and moving 3 percent at most per trip`() {
        forAll({ r -> List(r.intIn(1..40)) { r.trip() } to r.doubleIn(0.0, 0.05) }, cases = 400) { (trips, margin) ->
            val s = ConsumptionLearner.State()
            for (trip in trips) {
                val before = s.theta.copyOf()
                val offsets = if (s.observing) ConsumptionLearner.TODAY else ConsumptionLearner.offsets(s.theta, margin)
                ConsumptionLearner.learn(s, trip, offsets, 45_900)
                for (k in 0 until ConsumptionLearner.N) {
                    val t = s.theta[k]
                    assertTrue("finite $k", t.isFinite())
                    assertTrue("bounds $k: ${exp(t)}", exp(t) >= ConsumptionLearner.LOW[k] - 1e-9 && exp(t) <= ConsumptionLearner.HIGH[k] + 1e-9)
                    assertTrue("step $k", abs(t - before[k]) <= ConsumptionLearner.STEP + 1e-12)
                }
                for (i in 0 until ConsumptionLearner.N) {
                    assertTrue("variance $i", s.p[i][i].isFinite() && s.p[i][i] >= 0.0)
                    assertTrue("start's uncertainty $i", sqrt(s.p[i][i]) <= ConsumptionLearner.S0[i] + 1e-9)
                    for (j in 0 until ConsumptionLearner.N) {
                        assertTrue(s.p[i][j].isFinite())
                        assertEquals(s.p[i][j], s.p[j][i], 1e-15)
                        // A correlation, never beyond 1.
                        assertTrue(abs(s.p[i][j]) <= sqrt(s.p[i][i] * s.p[j][j]) + 1e-12)
                    }
                }
            }
            // The trips' distance and temperatures, as the learning keeps them.
            s.km = trips.size * 23.4
            s.fastKm = s.km * margin * 10
            s.tempMin = -3.5 + margin
            s.tempMax = 31.0 - margin
            val text = ConsumptionLearner.toJson(s).toString()
            val back = ConsumptionLearner.fromJson(JSONObject(text))!!
            assertEquals(text, ConsumptionLearner.toJson(back).toString())
        }
    }

    @Test fun `any text read as a state gives a valid state or none`() {
        forAll({ r ->
            val s = ConsumptionLearner.State()
            val json = ConsumptionLearner.toJson(s)
            // A number org.json cannot hold goes in as text, as a damaged file could have it.
            fun number(v: Double): Any = if (v.isFinite()) v else v.toString()
            when (r.intIn(0..5)) {
                0 -> json.put("theta", org.json.JSONArray().apply { repeat(r.intIn(0..8)) { put(number(r.value(-10.0, 10.0))) } })
                1 -> json.put("p", org.json.JSONArray().apply { repeat(r.intIn(0..8)) { put(org.json.JSONArray().apply { repeat(r.intIn(0..8)) { put(number(r.value(-1.0, 1.0))) } }) } })
                2 -> json.put("learned", r.intIn(-5..5)).put("km", number(r.value(-10.0, 1e6)))
                3 -> json.remove(r.oneOf(listOf("theta", "p", "learned", "stamp")))
                4 -> json.put("fastKm", number(r.value(-10.0, 1e6))).put("tempMin", number(r.value(-100.0, 100.0)))
                    .put("tempMax", number(r.value(-100.0, 100.0)))
                else -> json.put("paceHabit", number(r.value(-1.0, 5.0)))
            }
            json.toString()
        }, cases = 1_000) { text ->
            val s = runCatching { ConsumptionLearner.fromJson(JSONObject(text)) }.getOrNull() ?: return@forAll
            for (k in 0 until ConsumptionLearner.N) {
                assertTrue(s.theta[k].isFinite())
                assertTrue(s.p[k][k] >= 0.0 && sqrt(s.p[k][k]) <= ConsumptionLearner.S0[k] + 1e-9)
            }
            assertTrue(s.learned >= 0 && s.km >= 0.0 && s.paceHabit in 0.0..4.0)
            assertTrue(s.fastKm in 0.0..s.km)
            // Both ends or neither, in order, and temperatures.
            assertEquals(s.tempMin == null, s.tempMax == null)
            if (s.tempMin != null) assertTrue(s.tempMin!! in -60.0..70.0 && s.tempMin!! <= s.tempMax!! && s.tempMax!! <= 70.0)
        }
    }
}
