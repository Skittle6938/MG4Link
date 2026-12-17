package com.andrerinas.openheadunit.vehicle

import android.content.Context
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.utils.Settings
import com.andrerinas.openheadunit.vehicle.GuidedTrips.motorway
import com.andrerinas.openheadunit.vehicle.GuidedTrips.ownTrip
import com.andrerinas.openheadunit.vehicle.GuidedTrips.road
import com.andrerinas.openheadunit.vehicle.GuidedTrips.town
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.io.File
import kotlin.math.abs

/**
 * The other apps' learning (#114): MG4Link's own battery at arrival, shown while Waze or another
 * app guides. The six corrections of its model, learned from the model replayed on the real
 * driving against the battery, and its speed mix; kept apart from the learning for Maps.
 */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [33])
class OwnLearningTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val settings: Settings get() = App.provide(context).settings
    private val dir: File get() = File(context.filesDir, "consumption")

    @Before fun setUp() {
        context.getSharedPreferences(Settings.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        dir.deleteRecursively()
        ConsumptionLearning.forget()
        OwnLearning.forget()
        Mg4MapsEnergyModel.test = Mg4MapsEnergyModel.TestOverrides()
    }

    @After fun tearDown() {
        Mg4MapsEnergyModel.test = Mg4MapsEnergyModel.TestOverrides()
        ConsumptionLearning.forget()
        OwnLearning.forget()
        dir.deleteRecursively()
    }

    /**
     * 15 km of town and 60 of motorway guided by Waze, MG4Link's figure made with the model its
     * learning applies, on a car whose rolling resistance is 10 % above the base model and its air
     * drag 8 % below ([own]: the minutes Waze guided; Maps the others).
     */
    private fun waze(own: (Int) -> Boolean = { true }, rolling: Double = 1.10, air: Double = 0.92): TripLog {
        val maps = ConsumptionLearning.tripHeader(context)
        return ownTrip(OwnLearning.tripHeader(context), town(30) + motorway(30), rolling, air, own = own).also { t ->
            maps?.let { t.header.put(ConsumptionLearning.HEADER, it) }
        }
    }

    private fun end(trip: TripLog) {
        ConsumptionLearning.onTripEnd(context, trip)
        OwnLearning.onTripEnd(context, trip)
    }

    /** Trips of different shapes: the start reserve's share differs, so that it is told from the rolling. */
    private val shapes = listOf(town(30) + motorway(30), town(80) + road(20), road(60) + motorway(30), town(20) + road(30) + motorway(40))

    @Test fun `the first trips are only observed, then MG4Link's own model is corrected part by part`() {
        settings.otherAppsMarginPercent = 0
        fun trip(i: Int) = ownTrip(OwnLearning.tripHeader(context), shapes[i % shapes.size], 1.10, 0.92)
        repeat(ConsumptionLearner.WARMUP - 1) { end(trip(it)) }
        assertEquals(ConsumptionLearner.WARMUP - 1, OwnLearning.snapshot(context).learned)
        assertNull(OwnLearning.learned(context))
        assertNull(OwnLearning.mix(context))
        for (i in ConsumptionLearner.WARMUP - 1 until 30) end(trip(i))
        val learned = OwnLearning.learned(context)!!
        // The rolling resistance up, the air drag down, on their way to 1.10 and 0.92.
        assertTrue("${learned.rolling}", learned.rolling in 1.03f..1.10f)
        assertTrue("${learned.air}", learned.air in 0.92f..0.97f)
        // Together, what the model now gives replayed on each kind of trip is what the battery gives.
        for (shape in shapes) {
            val next = ConsumptionTrip.measure(ownTrip(OwnLearning.tripHeader(context), shape, 1.10, 0.92),
                ConsumptionLearner.TODAY, GuidedTrips.CAPACITY_WH, own = true)
            for (m in next.measurements) assertEquals("band ${m.band}", 1.0, m.realWh / m.predictedWh, 0.015)
        }
        // Its own margin, apart from Maps'.
        settings.otherAppsMarginPercent = 3
        settings.consumptionMarginPercent = 5
        assertEquals(0.03f, OwnLearning.learned(context)!!.margin, 1e-6f)
        // The journal: the gap at arrival of MG4Link's figure, and the same without the learning.
        val last = OwnLearning.entries(context).last()
        assertEquals(ConsumptionLearning.Outcome.LEARNED, last.outcome)
        assertNotNull(last.gapPercent)
        assertEquals(last.gapPercent!!, last.gapWithoutPercent!!, 1e-6)
    }

    @Test fun `a car as the base model describes it teaches nothing to correct`() {
        repeat(12) { end(waze(rolling = 1.0, air = 1.0)) }
        val learned = OwnLearning.learned(context)!!
        for (k in listOf(learned.rolling, learned.air, learned.reserve / 1.02f)) assertEquals(1.0, k.toDouble(), 0.02)
    }

    @Test fun `trips guided by another app never teach the learning for Maps, nor Maps' trips this one`() {
        settings.consumptionLearning = true
        repeat(3) { end(waze()) }
        assertEquals(3, OwnLearning.snapshot(context).learned)
        assertEquals(0, ConsumptionLearning.snapshot(context).learned)
        assertTrue(ConsumptionLearning.entries(context).isEmpty())
        repeat(2) { end(waze(own = { false })) }
        assertEquals(2, ConsumptionLearning.snapshot(context).learned)
        assertEquals(3, OwnLearning.snapshot(context).learned)
        assertEquals(3, OwnLearning.entries(context).size)
        // Maps took over on the way: the trip is the learning for Maps' only.
        end(waze(own = { it < 20 }))
        assertEquals(3, OwnLearning.snapshot(context).learned)
        assertEquals(3, ConsumptionLearning.snapshot(context).learned)
    }

    @Test fun `off, it starts nothing and corrects nothing`() {
        repeat(ConsumptionLearner.WARMUP + 2) { end(waze()) }
        assertNotNull(OwnLearning.learned(context))
        settings.otherAppsLearning = false
        assertNull(OwnLearning.tripHeader(context))
        assertNull(OwnLearning.learned(context))
        assertNull(OwnLearning.mix(context))
        assertTrue(!OwnLearning.paceInputs(context).on)
        // Nor without the battery sent to Maps, which all the energy figures need.
        settings.otherAppsLearning = true
        assertNotNull(OwnLearning.learned(context))
        settings.batteryForGoogleMaps = false
        assertNull(OwnLearning.learned(context))
    }

    @Test fun `a change of the option or margin during the trip, test values and a trip already read teach nothing`() {
        val trip = waze()
        OwnLearning.onSettingsChanged(context)
        end(trip)
        assertEquals(0, OwnLearning.snapshot(context).learned)
        assertEquals(ConsumptionLearning.Outcome.CHANGED, OwnLearning.entries(context).last().outcome)
        val again = waze()
        end(again)
        end(again)
        assertEquals(1, OwnLearning.snapshot(context).learned)
        assertEquals(2, OwnLearning.entries(context).size)
        val test = waze().also { it.header.put(ConsumptionLearning.TEST_VALUES, true) }
        end(test)
        assertEquals(1, OwnLearning.snapshot(context).learned)
        assertEquals(ConsumptionTrip.Skip.TEST_VALUES.name.lowercase(), OwnLearning.entries(context).last().outcome)
        // The margin changes nothing while the corrections are not applied yet: the trip still teaches.
        val margin = waze()
        settings.otherAppsMarginPercent = 4
        OwnLearning.onSettingsChanged(context, margin = true)
        end(margin)
        assertEquals(2, OwnLearning.snapshot(context).learned)
    }

    @Test fun `what it learned survives a restart, a reset brings it back to 1`() {
        repeat(ConsumptionLearner.WARMUP + 2) { end(waze()) }
        val learned = OwnLearning.learned(context)!!
        val mix = OwnLearning.mix(context)!!
        OwnLearning.forget()
        assertEquals(learned, OwnLearning.learned(context))
        assertArrayEquals(mix, OwnLearning.mix(context), 1e-9)
        assertEquals(ConsumptionLearner.WARMUP + 2, OwnLearning.entries(context).size)
        OwnLearning.freeze(context, true)
        end(waze())
        assertEquals(ConsumptionLearning.Outcome.FROZEN, OwnLearning.entries(context).last().outcome)
        assertEquals(learned, OwnLearning.learned(context))
        assertArrayEquals(mix, OwnLearning.mix(context), 1e-9)
        OwnLearning.reset(context)
        assertNull(OwnLearning.learned(context))
        assertEquals(0, OwnLearning.snapshot(context).learned)
        assertTrue(OwnLearning.entries(context).isEmpty())
        assertTrue(OwnLearning.mixSnapshot(context).factors.all { it == 1.0 })
        // Its files are its own, the learning for Maps' untouched.
        assertTrue(File(dir, "other.json").exists())
        assertTrue(!File(dir, "state.json").exists() || ConsumptionLearning.snapshot(context).learned == 0)
    }

    @Test fun `the speed mix stays within its bounds, each band learned apart`() {
        // An hour in town then 10 minutes of motorway: 43 km/h on average at the start, where the
        // air drag really is 3.4 times what that average gives: kept at 3 at most.
        repeat(20) { end(ownTrip(OwnLearning.tripHeader(context), town(60) + motorway(10), 1.0, 1.0)) }
        val mix = OwnLearning.mixSnapshot(context)
        assertTrue("${mix.factors[0]}", mix.factors[0] in 2.8..OwnLearning.MIX_HIGH)
        // Then 2.75 from the 40th minute (60 km/h), 1.25 from the 58th (105 km/h).
        assertTrue("${mix.factors[1]}", mix.factors[1] in 2.6..2.8)
        assertTrue("${mix.factors[2]}", mix.factors[2] in 1.2..1.3)
        assertArrayEquals(intArrayOf(20, 20, 20), mix.trips)
    }

    @Test fun `the speed mix of town then motorway`() {
        repeat(20) { end(waze()) }
        // 2.08 from 75 km/h at the start, 1.33 from 101 km/h at the 22nd minute, each a little less
        // than measured: the first trips count as a ×1 already there.
        val mix = OwnLearning.mix(context)!!
        assertEquals(1.0, mix[0], 0.0)
        assertTrue("${mix[1]}", mix[1] in 1.95..2.08)
        assertTrue("${mix[2]}", mix[2] in 1.28..1.33)
        assertArrayEquals(intArrayOf(0, 20, 20), OwnLearning.mixSnapshot(context).trips)
    }

    @Test fun `a trip at an even speed teaches a speed mix of 1`() {
        repeat(8) { end(ownTrip(OwnLearning.tripHeader(context), road(40), 1.0, 1.0)) }
        val mix = OwnLearning.mixSnapshot(context)
        assertEquals(1.0, mix.factors[1], 0.01)
        assertArrayEquals(intArrayOf(0, 8, 0), mix.trips)
        assertEquals(listOf(1.0, 1.0), listOf(mix.factors[0], mix.factors[2]))
    }
}
