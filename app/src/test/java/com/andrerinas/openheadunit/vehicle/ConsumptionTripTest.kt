package com.andrerinas.openheadunit.vehicle

import com.andrerinas.openheadunit.vehicle.ConsumptionTrip.Skip
import com.andrerinas.openheadunit.vehicle.GuidedTrips.drive
import com.andrerinas.openheadunit.vehicle.GuidedTrips.motorway
import com.andrerinas.openheadunit.vehicle.GuidedTrips.physical
import com.andrerinas.openheadunit.vehicle.GuidedTrips.road
import com.andrerinas.openheadunit.vehicle.GuidedTrips.town
import com.andrerinas.openheadunit.vehicle.GuidedTrips.warm
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/** What a recorded trip tells the consumption learning: Maps' forecasts against the battery, by speed band. */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [33])
class ConsumptionTripTest {

    private val cap = GuidedTrips.CAPACITY_WH
    private val today = ConsumptionLearner.TODAY

    private fun measure(trip: TripLog, testValues: Boolean = false) = ConsumptionTrip.measure(trip, today, cap, testValues)

    @Test fun `each speed band compares Maps' forecast with the battery, the start reserve in the first`() {
        // 20 km of town, then 40 km of motorway: Maps counts 120 and 180 Wh/km, the battery gives 130 and 190.
        val r = measure(drive(town(40, heatW = 600f) + motorway(20)))
        assertNull(r.skip)
        assertEquals(listOf(0, 2), r.measurements.map { it.band })
        val (slow, fast) = r.measurements
        // The reserve held back from Maps (500 Wh) is spent in town; the last minute has no forecast after it.
        assertEquals(20 * 120.0 + 500, slow.predictedWh, 5.0)
        assertEquals(20 * 130.0, slow.realWh, 5.0)
        assertEquals(38 * 180.0, fast.predictedWh, 5.0)
        assertEquals(38 * 190.0, fast.realWh, 5.0)
        // The whole trip, for the journal.
        assertEquals(500 + 20 * 120.0 + 40 * 180.0, r.whole!!.predictedWh, 5.0)
        assertEquals(20 * 130.0 + 40 * 190.0, r.whole!!.realWh, 5.0)
        // Shares as MG4Link sees them: air on the motorway, rolling, heating and the reserve in town.
        assertTrue(fast.h[ConsumptionLearner.AIR] > 0.6)
        assertTrue(slow.h[ConsumptionLearner.ROLLING] > slow.h[ConsumptionLearner.AIR])
        assertTrue(slow.h[ConsumptionLearner.HEAT] > 0.05 && fast.h[ConsumptionLearner.HEAT] == 0.0)
        assertTrue(slow.h[ConsumptionLearner.RESERVE] > 0.1 && fast.h[ConsumptionLearner.RESERVE] == 0.0)
        for (m in r.measurements) assertTrue(m.valid && m.h.sum() - m.h[ConsumptionLearner.COLD] < 1.0)
        assertEquals(60.0, r.km, 0.2)
        assertEquals(40.0 / 60, r.fastShare, 0.01)
        assertEquals(10.0, r.tempC!!, 0.0)
        assertTrue(r.heated && !r.cooled)
    }

    @Test fun `MG4Link's own forecasts are measured apart from Maps', by the model replayed on the real driving`() {
        // #114: Waze sends no forecast. The other apps' learning replays the model MG4Link used on
        // how the car was really driven, stretch by stretch: a battery that gives exactly that
        // matches it in each band.
        fun waze(rolling: Double, air: Double, rawShift: Int = 0) =
            drive(physical(town(30) + motorway(30), rolling, air), own = { true }, rawShift = rawShift) { _, s -> warm(s) }
        val exact = ConsumptionTrip.measure(waze(1.0, 1.0), today, cap, own = true)
        assertNull(exact.skip)
        assertEquals(listOf(0, 2), exact.measurements.map { it.band })
        for (m in exact.measurements) assertEquals(m.realWh, m.predictedWh, m.realWh * 0.01)
        // Twice the air drag really given: the motorway's band shows it, the town's hardly.
        val windy = ConsumptionTrip.measure(waze(1.0, 2.0), today, cap, own = true).measurements
        assertTrue("${windy[1].realWh / windy[1].predictedWh}", windy[1].realWh / windy[1].predictedWh > 1.6)
        assertTrue("${windy[0].realWh / windy[0].predictedWh}", windy[0].realWh / windy[0].predictedWh < 1.15)
        // The forecast at the start is kept for the journal, with the same figure without the learning.
        val shifted = ConsumptionTrip.measure(waze(1.0, 1.0, rawShift = 300), today, cap, own = true)
        assertEquals(shifted.whole!!.predictedWh - 300, shifted.rawPredictedWh!!, 0.5)
        // The speed mix: at the start, 75 km in an hour (the middle band) where 15 km of town and 60
        // of motorway were driven; from the 22nd minute, 64 km in 38 minutes (101 km/h).
        fun v2(kmh: Double) = (kmh / 3.6) * (kmh / 3.6)
        val mix = exact.mix!!
        assertTrue(mix[0].isNaN())
        assertEquals((15 * v2(30.0) + 60 * v2(120.0)) / 75 / v2(75.0), mix[1], 0.01)
        assertEquals((4 * v2(30.0) + 60 * v2(120.0)) / 64 / v2(64.0 * 60 / 38), mix[2], 0.01)
        // MG4Link's own never teach the learning for Maps.
        assertEquals(Skip.NO_FORECAST, measure(waze(1.0, 1.0)).skip)
        assertNull(measure(waze(1.0, 1.0)).mix)
        // Maps took over after 30 minutes: each learning reads only its own part of the trip.
        val mixed = drive(town(40, heatW = 600f) + motorway(20), own = { it < 30 })
        // From the 30th minute: 15 km of town behind, 45 km to go.
        assertEquals(45.0, measure(mixed).km, 0.5)
        assertEquals(60.0, ConsumptionTrip.measure(mixed, today, cap, own = true).km, 0.5)
    }

    @Test fun `a band needs enough energy, and two bands, else the whole trip is the measurement`() {
        val one = measure(drive(motorway(30)))
        assertNull(one.skip)
        assertEquals(listOf(-1), one.measurements.map { it.band })
        // Road and motorway, but only 2 minutes of road: too little to be a band of its own.
        val short = measure(drive(road(2) + motorway(30)))
        assertEquals(listOf(-1), short.measurements.map { it.band })
        val three = measure(drive(town(30) + road(15) + motorway(15)))
        assertEquals(listOf(0, 1, 2), three.measurements.map { it.band })
    }

    @Test fun `a change of what was sent cuts its stretch, a model too fresh both around it`() {
        val base = measure(drive(town(40) + motorway(20))).measurements[1].predictedWh
        // The air drag sent changed for the forecasts from the 50th minute: the stretch across the change teaches nothing.
        val changed = measure(drive(town(40) + motorway(20)) { i, s -> if (i >= 50) GuidedTrips.sent(s.reserveWh, 0.46f) else s })
        assertEquals(base - 2 * 180.0, changed.measurements[1].predictedWh, 5.0)
        // The 45th forecast came less than a minute after a new model: Maps may not have used it yet.
        val fresh = measure(drive(town(40) + motorway(20)) { i, s -> if (i == 45) TripLog.Sent(s.reserveWh, null, null, null, null, null) else s })
        assertEquals(base - 2 * 2 * 180.0, fresh.measurements[1].predictedWh, 5.0)
    }

    @Test fun `a trip that ended short of where Maps was going teaches nothing`() {
        assertEquals(Skip.ELSEWHERE, measure(drive(motorway(30), extraKm = 10.0)).skip)
        // Within 1 km and 5 % of the distance left: arrived.
        assertNull(measure(drive(motorway(30), extraKm = 0.5)).skip)
    }

    @Test fun `too short, too little battery, a jump of the gauge or test values, left out`() {
        // Under 10 km and under 8 % used: too short.
        assertEquals(Skip.SHORT, measure(drive(town(16))).skip)
        // 10 km or 8 % is enough, either one: 15 km with little battery used, or 8 km with 8 % used.
        assertNull(measure(drive(town(30, real = 40.0, maps = 40.0))).skip)
        assertNull(measure(drive(town(16, real = 540.0, maps = 520.0))).skip)
        assertEquals(Skip.GAUGE, measure(drive(motorway(30), gauge = 1.15)).skip)
        // No battery power from the car: said as such, not as a jump of the gauge.
        assertEquals(Skip.NO_POWER, measure(drive(motorway(30), power = false)).skip)
        assertNull(measure(drive(motorway(30), gauge = 1.05)).skip)
        assertEquals(Skip.TEST_VALUES, measure(drive(motorway(30)), testValues = true).skip)
    }

    @Test fun `a typed forecast, rows of an older version or no capacity, nothing to measure`() {
        assertEquals(Skip.NO_FORECAST, measure(drive(motorway(30), typed = 40)).skip)
        val old = drive(motorway(30))
        val rows = old.mapsForecasts.map { it.copyOf(TripLog.BASE_FIELDS) }
        old.mapsForecasts.clear()
        old.mapsForecasts += rows
        assertEquals(Skip.NO_FORECAST, measure(old).skip)
        assertEquals(Skip.NO_FORECAST, ConsumptionTrip.measure(drive(motorway(30)), today, 0).skip)
        assertEquals(Skip.NO_FORECAST, measure(TripLog(GuidedTrips.header(), null, 80f)).skip)
    }

    @Test fun `the rows come back from the saved trip as they were`() {
        val trip = drive(town(40) + motorway(20))
        val back = TripLog.fromJson(JSONObject(trip.toJson().toString()))
        val a = measure(trip)
        val b = measure(back)
        assertEquals(a.measurements.size, b.measurements.size)
        for ((x, y) in a.measurements.zip(b.measurements)) {
            assertEquals(x.predictedWh, y.predictedWh, 1.0)
            assertEquals(x.realWh, y.realWh, 1.0)
            for (k in 0 until ConsumptionLearner.N) assertEquals(x.h[k], y.h[k], 1e-3)
        }
    }

    @Test fun `the forecast splits into its parts as Maps computes them`() {
        val f = DoubleArray(TripLog.FORECAST_FIELDS.size)
        f[TripLog.F_A] = 170.0
        f[TripLog.F_C] = 0.45
        f[TripLog.F_TEMP] = 0.0
        val p = ConsumptionTrip.parts(f, km = 10.0, v2Km = 1_000.0, movingS = 600.0, heatWs = 3_600_000.0, coolWs = 0.0, reserveWh = 300.0,
            offsets = DoubleArray(ConsumptionLearner.N))
        val rolling = 170.0 / Mg4MapsEnergyModel.DRIVETRAIN * 10 * 1.08 / 3.6
        assertEquals(rolling, p[ConsumptionLearner.ROLLING], 0.01)
        // At 0 °C, the cold's share of the rolling force sent.
        val s = 1.0 / Mg4MapsEnergyModel.coldFactor(0f) - 1
        assertEquals(rolling * s / (1 + s), p[ConsumptionLearner.COLD], 0.01)
        assertEquals(0.45 / Mg4MapsEnergyModel.DRIVETRAIN * 1_000 * 1.08 / 3.6, p[ConsumptionLearner.AIR], 0.01)
        assertEquals(1_000 * 1.02, p[ConsumptionLearner.HEAT], 0.01)
        assertEquals(300.0, p[ConsumptionLearner.RESERVE], 0.0)
        assertEquals(400 * 600 / 3600.0 * 1.02, p[6], 0.01)
        // With the heating sent 20 % higher, its part is too.
        val more = ConsumptionTrip.parts(f, 10.0, 1_000.0, 600.0, 3_600_000.0, 0.0, 300.0, DoubleArray(6).also { it[ConsumptionLearner.HEAT] = kotlin.math.ln(1.2) })
        assertEquals(1_200 * 1.02, more[ConsumptionLearner.HEAT], 0.01)
        // Shares leave the cold out of the total: it is part of the rolling one.
        val h = ConsumptionTrip.shares(p)
        assertEquals(1.0, h.sum() - h[ConsumptionLearner.COLD] + p[6] / (p.sum() - p[ConsumptionLearner.COLD]), 1e-9)
    }
}
