package com.andrerinas.openheadunit.vehicle

import com.andrerinas.openheadunit.vehicle.ConsumptionLearner.Measurement
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * The study's simulator (13 Dec 2026), ported: years of driving whose truth is known, Maps
 * forecasting with what MG4Link sends, the learning fed by speed bands as the trips give them.
 * Maps' forecast for two reference trips, a daily one and a motorway one, must come within reach
 * of the truth and stay there; a base model that is already right must stay so.
 */
class ConsumptionSimulationTest {

    private val cap = 45_900.0
    private val mass = 1_710.0
    private val g = 9.81
    private val drivetrain = Mg4MapsEnergyModel.DRIVETRAIN.toDouble()
    private val google = ConsumptionTrip.GOOGLE_ROAD
    private val aux = ConsumptionTrip.GOOGLE_AUX
    private val margin = 0.02

    /** Road kinds: Google's speed (km/h), mean of v² over the square of the mean speed (stop and go). */
    private val kinds = mapOf("urban" to (33.0 to 1.35), "road" to (78.0 to 1.06), "expr" to (108.0 to 1.03), "motor" to (122.0 to 1.02))
    private val fast = setOf("expr", "motor")
    private val bands = listOf(setOf("urban"), setOf("road"), fast)

    private class Stretch(val kind: String, val km: Double, val googleKmh: Double, val v2: Double)

    private class Trip(
        val stretches: List<Stretch>, val km: Double, val temp: Double, val weather: Double, val heat: Boolean, val cool: Boolean,
        val guided: Boolean,
        /** The real world's, unknown to Maps and to MG4Link: wind, rain, load, pace of the day, stop and go, heating, warm-up. */
        val wind: Double = 1.0, val rain: Double = 1.0, val load: Double = 1.0, val pace: Double = 1.0, val stopGo: Double = 1.0,
        val heatUse: Double = 1.0, val resUse: Double = 1.0,
        /** Google's own error, the battery's estimate drift, and each band's from two forecasts. */
        val googleNoise: Double = 0.0, val socNoise: Double = 0.0, val bandNoise: Random? = null,
    )

    /** Multipliers of the base model's six parts that are really right, and the driver's pace by road kind. */
    private class Truth(val name: String, val k: DoubleArray, val pace: Map<String, Double>)

    private val right = Truth("right", DoubleArray(6) { 1.0 }, emptyMap())

    /** The study's plausible gaps, brought from today's model (+5 % on rolling and air) to the base. */
    private val plausible = Truth("plausible", doubleArrayOf(1.05 * 1.0515, 0.70, 1.0 * 1.0495, 1.30, 1.25, 0.70),
        mapOf("road" to 1.02, "expr" to 1.035, "motor" to 1.04))

    /** A model wrong by 10 to 60 %, within what the bounds can take. */
    private val strong = Truth("strong", doubleArrayOf(1.12, 1.30, 1.10, 1.45, 1.50, 1.60),
        mapOf("road" to 1.02, "expr" to 1.03, "motor" to 1.04))

    private fun Random.normal(mean: Double, sd: Double) = mean + sd * nextGaussian()

    private fun trip(r: Random, kind: String, base: Double): Trip {
        val (mix, km) = when (kind) {
            "commute" -> mapOf("urban" to 0.3, "road" to 0.4, "expr" to 0.3) to 24 + 12 * r.nextDouble()
            "town" -> mapOf("urban" to 0.8, "road" to 0.2) to 12 + 13 * r.nextDouble()
            "medium" -> mapOf("urban" to 0.1, "road" to 0.4, "expr" to 0.3, "motor" to 0.2) to 40 + 50 * r.nextDouble()
            else -> mapOf("urban" to 0.04, "road" to 0.08, "motor" to 0.88) to 100 + 60 * r.nextDouble()
        }
        val stretches = mix.map { (k, share) -> Stretch(k, km * share, kinds.getValue(k).first * r.normal(1.0, 0.04), kinds.getValue(k).second) }
        val t = base + r.normal(0.0, 2.5)
        return Trip(stretches, km, t, t + r.normal(0.0, 1.5), t < 16 && r.nextDouble() < 0.85, t > 23 && r.nextDouble() < 0.8,
            guided = r.nextDouble() < 0.65,
            wind = r.normal(1.0, 0.07),
            rain = if (r.nextDouble() < (if (t < 12) 0.28 else 0.12)) 1.08 + 0.14 * r.nextDouble() else 1.0,
            load = if (r.nextDouble() < 0.10) 1.08 else 1.0,
            pace = r.normal(1.0, 0.025), stopGo = 1.0 + 0.1 * r.nextDouble(), heatUse = r.normal(1.0, 0.15),
            resUse = max(0.2, r.normal(1.0, 0.35)), googleNoise = r.normal(0.0, 0.012), socNoise = r.normal(0.0, 0.03),
            bandNoise = Random(r.nextLong()))
    }

    private fun year(seed: Long): List<Trip> {
        val r = Random(seed)
        val out = mutableListOf<Trip>()
        for (day in 0 until 365) {
            // Day 0 is mid-December: about 4 °C mid-January, 21 °C mid-July.
            val base = 12.5 - 8.5 * cos(2 * PI * (day - 33) / 365.0) + r.normal(0.0, 3.0)
            if (day % 7 < 5) {
                out += trip(r, "commute", base)
                out += trip(r, "commute", base + 2)
            } else {
                val x = r.nextDouble()
                out += trip(r, if (x < 0.4) "town" else if (x < 0.8) "medium" else "commute", base + 1)
            }
            if (r.nextDouble() < 1 / 21.0) out += trip(r, "long", base + 1)
        }
        return out
    }

    private fun warm(t: Double) = Mg4MapsEnergyModel.warmFactor(t.toFloat()).toDouble()
    private fun surcharge(t: Double) = 1.0 / Mg4MapsEnergyModel.coldFactor(t.toFloat()) - 1.0
    private fun density(t: Double) = Mg4MapsEnergyModel.airDensityFactor(t.toFloat()).toDouble()
    private fun extraW(t: Double) = max(0.0, Mg4MapsEnergyModel.rowAt(Mg4MapsEnergyModel.AUX_W, t.toFloat()) - Mg4MapsEnergyModel.ELECTRONICS_W.toDouble())

    private fun reserveFull(t: Double, heat: Boolean, cool: Boolean): Double {
        var wh = 300.0
        if (heat && t < 21) wh += 112.5 * (21 - t) else if (cool && t > 21) wh += 15.0 * (t - 21)
        if (t < 5) wh += 100.0 * (5 - t)
        return min(wh, 3_500.0)
    }

    private fun routeShare(km: Double): Double {
        var share = min(1.0, km / 15.0)
        if (km < 5) share *= (km / 5.0) * (km / 5.0)
        return share
    }

    private enum class Mode {
        /** What Maps computes: Google's speeds, its weather's temperature for the air and the climate. */
        MAPS,
        /** What MG4Link sees: the speeds driven, the car's temperature, no idea of the day's conditions. */
        VIEW,
        /** What the battery gives. */
        REAL,
    }

    /**
     * The energy over [kindsIn] stretches of [trip] (all with null) by part: rolling with its cold
     * surcharge, the surcharge alone, air, heating, A/C, start reserve, electronics; [k] multiplies
     * the base model's parts.
     */
    private fun parts(trip: Trip, k: DoubleArray, truth: Truth, mode: Mode, kindsIn: Set<String>?): DoubleArray {
        val e = DoubleArray(7)
        val tAir = if (mode == Mode.MAPS) trip.weather else trip.temp
        val a = mass * g * Mg4MapsEnergyModel.ROLLING_BASE / drivetrain
        val c = Mg4MapsEnergyModel.C_BASE / drivetrain
        var hours = 0.0
        for (s in trip.stretches) {
            if (kindsIn != null && s.kind !in kindsIn) continue
            val v = s.googleKmh * if (mode == Mode.MAPS) 1.0 else truth.pace.getOrDefault(s.kind, 1.0) * trip.pace
            val m = s.km * 1000.0
            var rolling = google * a * k[0] * warm(trip.temp) * m / 3600.0
            var cold = rolling * k[1] * surcharge(trip.temp)
            var air = google * c * k[2] * density(tAir) * (v / 3.6) * (v / 3.6) * s.v2 * m / 3600.0
            if (mode == Mode.REAL) {
                rolling *= trip.rain * trip.load
                cold *= trip.rain * trip.load
                air *= trip.wind
                if (s.kind == "urban") {
                    rolling *= trip.stopGo
                    air *= trip.stopGo
                }
            }
            e[0] += rolling + cold
            e[1] += cold
            e[2] += air
            hours += s.km / v
        }
        val real = mode == Mode.REAL
        if (trip.heat && tAir < 20) e[3] = aux * k[3] * extraW(tAir) * (if (real) trip.heatUse else 1.0) * hours
        if (trip.cool && tAir > 20) e[4] = aux * k[4] * extraW(tAir) * hours
        // The start reserve goes in the first stretch driven.
        if (kindsIn == null || trip.stretches.first().kind in kindsIn) {
            e[5] = reserveFull(trip.temp, trip.heat, trip.cool) * routeShare(trip.km) * k[5] * (if (real) trip.resUse else 1.0)
        }
        e[6] = aux * Mg4MapsEnergyModel.ELECTRONICS_W * hours
        return e
    }

    private fun total(e: DoubleArray) = e.indices.filter { it != ConsumptionLearner.COLD }.sumOf { e[it] }

    /** Maps' forecast and the battery's real energy over [kindsIn], with the shares MG4Link works out. */
    private fun observe(trip: Trip, sent: DoubleArray, truth: Truth, kindsIn: Set<String>?, band: Int): Measurement {
        var maps = total(parts(trip, sent, truth, Mode.MAPS, kindsIn)) * (1 + trip.googleNoise)
        var real = total(parts(trip, truth.k, truth, Mode.REAL, kindsIn)) * (1 + trip.socNoise)
        if (kindsIn != null && trip.bandNoise != null) {
            // Maps' forecast moves with the traffic between two forecasts.
            maps = maps * (1 + trip.bandNoise.normal(0.0, 0.02)) + trip.bandNoise.normal(0.0, 60.0)
            real *= 1 + trip.bandNoise.normal(0.0, 0.02)
        }
        return Measurement(maps, real, ConsumptionTrip.shares(parts(trip, sent, truth, Mode.VIEW, kindsIn)), band)
    }

    /**
     * Two reference trips on an average day (the rain, the load and the town's stop and go at their
     * mean: what the learning is to match): 31 km heated at 10 °C, and 150 km mostly motorway at 15 °C.
     */
    private fun averageDay(stretches: List<Stretch>, km: Double, t: Double, heat: Boolean) =
        Trip(stretches, km, t, t, heat, false, guided = true, rain = 1 + (if (t < 12) 0.28 else 0.12) * 0.15, load = 1.008, stopGo = 1.05)

    private val daily = averageDay(listOf(Stretch("urban", 9.3, 33.0, 1.35), Stretch("road", 12.4, 78.0, 1.06), Stretch("expr", 9.3, 108.0, 1.03)),
        31.0, 10.0, heat = true)
    private val motorway = averageDay(listOf(Stretch("urban", 6.0, 33.0, 1.35), Stretch("road", 12.0, 78.0, 1.06), Stretch("motor", 132.0, 122.0, 1.02)),
        150.0, 15.0, heat = false)

    /** Maps' forecast for a reference trip against the truth: +0.02 is 2 % too much. */
    private fun referenceError(trip: Trip, sent: DoubleArray, truth: Truth): Double =
        total(parts(trip, sent, truth, Mode.MAPS, null)) / total(parts(trip, truth.k, truth, Mode.REAL, null)) - 1

    /** The multipliers sent against the base model: today's while observing or to check, else the learned ones with [m]. */
    private fun sent(s: ConsumptionLearner.State, m: Double = margin): DoubleArray =
        (if (s.observing || s.check) ConsumptionLearner.TODAY else ConsumptionLearner.offsets(s.theta, m)).map { exp(it) }.toDoubleArray()

    /**
     * A year: the reference errors after each trip learned, and for every guided trip from the
     * fourth month on, Maps' error at arrival in points of battery with the learning and without it.
     */
    private class Run(val errors: List<Pair<Double, Double>>, val withPoints: List<Double>, val withoutPoints: List<Double>,
        val state: ConsumptionLearner.State)

    private val today = ConsumptionLearner.TODAY.map { exp(it) }.toDoubleArray()

    /** A year with [truth], the steps and bounds checked on the way. */
    private fun run(seed: Long, truth: Truth): Run {
        val s = ConsumptionLearner.State()
        val errors = mutableListOf<Pair<Double, Double>>()
        val with = mutableListOf<Double>()
        val without = mutableListOf<Double>()
        val trips = year(seed)
        for ((n, trip) in trips.withIndex()) {
            val k = sent(s)
            val offsets = k.map { kotlin.math.ln(it) }.toDoubleArray()
            val whole = observe(trip, k, truth, null, -1)
            if (trip.guided && n >= trips.size / 4) {
                val maps = total(parts(trip, today, truth, Mode.MAPS, null)) * (1 + trip.googleNoise)
                with += (whole.realWh - whole.predictedWh) / cap * 100
                without += (whole.realWh - maps) / cap * 100
            }
            if (!trip.guided || trip.km < 10 || whole.realWh < 0.08 * cap) continue
            val split = bands.mapIndexedNotNull { i, b ->
                observe(trip, k, truth, b, i).takeIf { it.predictedWh >= ConsumptionTrip.MIN_BAND_WH && it.realWh >= ConsumptionTrip.MIN_BAND_WH }
            }
            val before = s.theta.copyOf()
            ConsumptionLearner.learn(s, if (split.size >= ConsumptionTrip.MIN_BANDS) split else listOf(whole), offsets, cap.toInt())
            for (i in 0 until 6) {
                assertTrue(abs(s.theta[i] - before[i]) <= ConsumptionLearner.STEP + 1e-12)
                assertTrue(exp(s.theta[i]) >= ConsumptionLearner.LOW[i] - 1e-9 && exp(s.theta[i]) <= ConsumptionLearner.HIGH[i] + 1e-9)
            }
            // Judged without the margin, which is there to be pessimistic on purpose.
            val now = sent(s, 0.0)
            errors += referenceError(daily, now, truth) to referenceError(motorway, now, truth)
        }
        return Run(errors, with, without, s)
    }

    private fun List<Double>.median() = sorted().let { (it[(size - 1) / 2] + it[size / 2]) / 2 }

    private fun List<Double>.rms() = kotlin.math.sqrt(sumOf { it * it } / size)

    private fun Pair<Double, Double>.within(band: Double) = abs(first) <= band && abs(second) <= band

    /** Trips learned before both reference trips are within [band] of the truth for [stay] trips in a row; null if never. */
    private fun settled(errors: List<Pair<Double, Double>>, band: Double = 0.03, stay: Int = 30): Int? =
        (0..errors.size - stay).firstOrNull { i -> (i until i + stay).all { errors[it].within(band) } }

    private val seeds = 1L..10L

    @Test fun `with gaps in every part, Maps' forecast comes within 3 percent and mostly stays there`() {
        // Truth, most trips to settle (median), and the typical error at arrival against without the learning:
        // at most this in any year, and this on average.
        for ((truth, medianAtMost, ratio) in listOf(Triple(plausible, 40.0, 1.1 to 0.9), Triple(strong, 90.0, 0.7 to 0.6))) {
            val settle = mutableListOf<Double>()
            val inside = mutableListOf<Double>()
            val ratios = mutableListOf<Double>()
            for (seed in seeds) {
                val r = run(seed, truth)
                val at = settled(r.errors)
                assertTrue("${truth.name} seed $seed never settled", at != null && at <= 150)
                settle += at!!.toDouble()
                // From the third month on: within 3 % most of the time, never far off.
                val after = r.errors.drop(60)
                inside += after.count { it.within(0.03) }.toDouble() / after.size
                val worst = after.maxOf { maxOf(abs(it.first), abs(it.second)) }
                assertTrue("${truth.name} seed $seed worst $worst", worst <= 0.08)
                assertTrue("${truth.name} seed $seed: ${r.state.check}", !r.state.check)
                // And the arrival is better forecast than without the learning.
                ratios += r.withPoints.rms() / r.withoutPoints.rms()
                assertTrue("${truth.name} seed $seed: ${r.withPoints.rms()} against ${r.withoutPoints.rms()}", ratios.last() <= ratio.first)
            }
            assertTrue("${truth.name} ratios $ratios", ratios.average() <= ratio.second)
            assertTrue("${truth.name} median ${settle.median()}", settle.median() <= medianAtMost)
            assertTrue("${truth.name} inside $inside", inside.min() >= 0.65 && inside.average() >= 0.85)
        }
    }

    @Test fun `a base model that is already right is not made worse`() {
        for (seed in seeds) {
            val r = run(seed, right)
            // The margin and the day's conditions aside, the typical error at arrival stays as it was.
            assertTrue("seed $seed: ${r.withPoints.rms()} against ${r.withoutPoints.rms()}", r.withPoints.rms() <= r.withoutPoints.rms() * 1.1)
            // The coefficients may trade with each other (heating, cold and rain come together), the forecasts stay close.
            val worst = r.errors.drop(60).maxOf { maxOf(abs(it.first), abs(it.second)) }
            assertTrue("seed $seed worst $worst", worst <= 0.07)
            assertTrue(!r.state.check)
        }
    }
}
