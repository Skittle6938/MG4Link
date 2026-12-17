package com.andrerinas.openheadunit.vehicle

import android.content.Context
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.utils.Settings
import com.andrerinas.openheadunit.vehicle.GuidedTrips.drive
import com.andrerinas.openheadunit.vehicle.GuidedTrips.motorway
import com.andrerinas.openheadunit.vehicle.GuidedTrips.ownTrip
import com.andrerinas.openheadunit.vehicle.GuidedTrips.town
import com.andrerinas.openheadunit.vehicle.TrueSocTest.Companion.CURVED
import com.andrerinas.openheadunit.vehicle.TrueSocTest.Companion.key
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.io.File

/**
 * MG4Dash's True SOC turned on or off during a trip, or its table moved much: Maps got its energy
 * in another scale on the way, so neither consumption learning reads the trip (plan of 17 Dec 2026).
 */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [33])
class TrueSocTripTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val settings: Settings get() = App.provide(context).settings
    private val dir: File get() = File(context.filesDir, "consumption")
    private val table = TrueSoc.parse(key(CURVED)).table!!
    private val moved = TrueSoc.parse(key(CURVED.toMutableList().also { it[10] += 1.5 })).table!!

    @Before fun setUp() {
        context.getSharedPreferences(Settings.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        dir.deleteRecursively()
        ConsumptionLearning.forget()
        OwnLearning.forget()
        TrueSoc.forget()
        Mg4MapsEnergyModel.test = Mg4MapsEnergyModel.TestOverrides()
        settings.consumptionLearning = true
        settings.otherAppsLearning = true
    }

    @After fun tearDown() {
        ConsumptionLearning.forget()
        OwnLearning.forget()
        TrueSoc.forget()
        dir.deleteRecursively()
    }

    /** A trip guided by Maps, with the learning's header of now. */
    private fun maps(): TripLog = drive(town(40) + motorway(20)).also { t ->
        ConsumptionLearning.tripHeader(context)?.let { t.header.put(ConsumptionLearning.HEADER, it) }
    }

    /** A trip guided by Waze, with the other apps' learning's header of now. */
    private fun waze(): TripLog = ownTrip(OwnLearning.tripHeader(context), town(30) + motorway(30), 1.10, 0.92)

    @Test fun `turned on during a trip guided by Maps, the trip teaches nothing, once marked`() {
        val trip = maps()
        assertTrue(TripRecorder.scaleChanged(context, trip, null, table))
        assertTrue(trip.header.getBoolean(TripRecorder.TRUE_SOC_CHANGED))
        assertFalse("once per trip", TripRecorder.scaleChanged(context, trip, table, null))
        ConsumptionLearning.onTripEnd(context, trip)
        assertEquals(ConsumptionLearning.Outcome.CHANGED, ConsumptionLearning.entries(context).last().outcome)
        assertEquals(0, ConsumptionLearning.snapshot(context).learned)
        // The next trip, in one scale all along, teaches.
        ConsumptionLearning.onTripEnd(context, maps())
        assertEquals(1, ConsumptionLearning.snapshot(context).learned)
    }

    @Test fun `turned off during a trip guided by another app, the trip teaches nothing`() {
        val trip = waze()
        assertTrue(TripRecorder.scaleChanged(context, trip, table, null))
        OwnLearning.onTripEnd(context, trip)
        assertEquals(ConsumptionLearning.Outcome.CHANGED, OwnLearning.entries(context).last().outcome)
        assertEquals(0, OwnLearning.snapshot(context).learned)
    }

    @Test fun `a point moved by 2 or less changes nothing`() {
        val trip = waze()
        assertFalse(TripRecorder.scaleChanged(context, trip, table, moved))
        assertFalse(TripRecorder.scaleChanged(context, trip, null, null))
        assertFalse(trip.header.has(TripRecorder.TRUE_SOC_CHANGED))
        OwnLearning.onTripEnd(context, trip)
        assertNotEquals(ConsumptionLearning.Outcome.CHANGED, OwnLearning.entries(context).last().outcome)
        assertEquals(1, OwnLearning.snapshot(context).learned)
    }

    @Test fun `a trip's table and its mark come back with it after a restart`() {
        val trip = maps()
        trip.header.put(TripRecorder.TRUE_SOC, table.raw)
        TripRecorder.scaleChanged(context, trip, table, null)
        val back = TripLog.fromJson(trip.toJson())
        assertEquals(table.raw, back.header.getString(TripRecorder.TRUE_SOC))
        assertTrue(back.header.getBoolean(TripRecorder.TRUE_SOC_CHANGED))
        assertEquals(table.raw, TrueSoc.parse(back.header.getString(TripRecorder.TRUE_SOC)).table!!.raw)
    }
}
