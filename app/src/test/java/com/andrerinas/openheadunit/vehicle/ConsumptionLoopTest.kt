package com.andrerinas.openheadunit.vehicle

import android.content.Context
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.utils.Settings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.io.File
import java.util.Random

/**
 * The consumption learning's whole loop, as on the car: the model sent to Maps (with what was
 * learned so far), Maps' forecasts made with it, the battery really used by a car that differs from
 * the base model, each trip measured by its speed bands and learned at its end. Maps' forecast at
 * arrival ends up right to 3 %, the margin on top.
 */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [33])
class ConsumptionLoopTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val settings: Settings get() = App.provide(context).settings
    private val variant = Mg4Variant.STANDARD
    private val tempC = 15f

    /** The real car: more rolling resistance and drag than the base model, Maps' own losses aside. */
    private val truth = Mg4MapsEnergyModel.Learned(rolling = 1.22f, cold = 1f, air = 1.20f, heat = 1f, cool = 1f, margin = 0f,
        live = 1f, reserve = 1f)

    @Before fun setUp() {
        context.getSharedPreferences(Settings.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        File(context.filesDir, "consumption").deleteRecursively()
        ConsumptionLearning.forget()
        Mg4MapsEnergyModel.test = Mg4MapsEnergyModel.TestOverrides()
        settings.consumptionLearning = true
    }

    @After fun tearDown() {
        ConsumptionLearning.forget()
        File(context.filesDir, "consumption").deleteRecursively()
    }

    /** What Maps is sent now, the climate off. */
    private fun sent(): Mg4MapsEnergyModel.Model =
        Mg4MapsEnergyModel.build(variant, tempC, false, acOn = false, learned = ConsumptionLearning.learned(context))

    /** Wh per km at [kmh]: as Maps counts it with [model] (its own losses on top), or as the battery gives it. */
    private fun whPerKm(model: Mg4MapsEnergyModel.Model, kmh: Double, maps: Boolean): Double {
        val v = kmh / 3.6
        val road = (model.a + model.c * v * v) / Mg4MapsEnergyModel.DRIVETRAIN / 3.6
        val electronics = Mg4MapsEnergyModel.ELECTRONICS_W / kmh
        return if (maps) road * ConsumptionTrip.GOOGLE_ROAD + electronics * ConsumptionTrip.GOOGLE_AUX else road + electronics
    }

    private fun minutes(n: Int, kmh: Double, model: Mg4MapsEnergyModel.Model, real: Mg4MapsEnergyModel.Model, day: Double) =
        List(n) { GuidedTrips.Minute(kmh, whPerKm(model, kmh, true), whPerKm(real, kmh, false) * day) }

    /** Maps' forecast against the energy used, over a trip of town, road and motorway, with the model sent now. */
    private fun ratio(real: Mg4MapsEnergyModel.Model): Double {
        val model = sent()
        val trip = minutes(20, 30.0, model, real, 1.0) + minutes(15, 80.0, model, real, 1.0) + minutes(30, 120.0, model, real, 1.0)
        return trip.sumOf { it.km * it.mapsWhPerKm } / trip.sumOf { it.km * it.realWhPerKm }
    }

    @Test fun `Maps' forecast comes right to 3 percent, the margin on top, from guided trips`() {
        val real = Mg4MapsEnergyModel.build(variant, tempC, false, acOn = false, learned = truth)
        val before = ratio(real)
        // Today's model: Maps forecasts about 6 % too little for this car.
        assertTrue("before $before", before < 0.96)
        val random = Random(7)
        repeat(40) {
            val model = sent()
            val header = ConsumptionLearning.tripHeader(context)!!
            // The day's conditions: a few % either way on the whole trip.
            val day = 1 + random.nextGaussian() * 0.02
            val trip = minutes(15 + random.nextInt(20), 30.0, model, real, day) +
                minutes(20 + random.nextInt(20), 80.0, model, real, day) +
                minutes(random.nextInt(45), 120.0, model, real, day)
            val log = GuidedTrips.drive(trip, reserveWh = 0.0) { _, s ->
                TripLog.Sent(s.reserveWh, model.a, model.c, model.aux.sumOf { it.second }, tempC, 1f)
            }
            log.header.put(ConsumptionLearning.HEADER, header)
            ConsumptionLearning.onTripEnd(context, log)
        }
        val s = ConsumptionLearning.snapshot(context)
        assertTrue("learned ${s.learned}", s.learned >= 30)
        assertTrue(!s.check && !s.frozen)
        val after = ratio(real)
        assertEquals("after $after", 1 + settings.consumptionMarginPercent / 100.0, after, 0.03)
        // And the journal says so: Maps' gap at arrival over the last trips, under 1 % of the battery.
        val gaps = ConsumptionLearning.entries(context).takeLast(10).mapNotNull { it.gapPercent }
        assertEquals(10, gaps.size)
        assertEquals("gaps $gaps", 0.0, gaps.average(), 1.0)
    }
}
