package com.andrerinas.openheadunit.vehicle

import android.content.Context
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.utils.Settings
import com.andrerinas.openheadunit.vehicle.GuidedTrips.drive
import com.andrerinas.openheadunit.vehicle.GuidedTrips.motorway
import com.andrerinas.openheadunit.vehicle.GuidedTrips.town
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import kotlin.math.exp
import kotlin.math.ln

/**
 * The consumption learning around its arithmetic: the option, the observed first trips, what Maps
 * is sent, the files it keeps and how it survives a restart, a damaged file, a reset or a change.
 */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [33])
class ConsumptionLearningTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val settings: Settings get() = App.provide(context).settings
    private val dir: File get() = File(context.filesDir, "consumption")

    @Before fun setUp() {
        context.getSharedPreferences(Settings.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        dir.deleteRecursively()
        ConsumptionLearning.forget()
        Mg4MapsEnergyModel.test = Mg4MapsEnergyModel.TestOverrides()
        settings.consumptionLearning = true
    }

    @After fun tearDown() {
        Mg4MapsEnergyModel.test = Mg4MapsEnergyModel.TestOverrides()
        ConsumptionLearning.forget()
        dir.deleteRecursively()
    }

    /** A guided trip of 20 km in town and 40 on the motorway, recorded with the learning's header of now. */
    private fun trip(capacityKwh: Double? = null, version: String? = null): TripLog {
        val header = ConsumptionLearning.tripHeader(context)
        return drive(town(40) + motorway(20)).also { t ->
            header?.let { t.header.put(ConsumptionLearning.HEADER, it) }
            capacityKwh?.let { t.header.put("capacitySentKwh", it) }
            version?.let { t.header.put("version", it) }
        }
    }

    private fun learnTrips(n: Int) = repeat(n) { ConsumptionLearning.onTripEnd(context, trip()) }

    @Test fun `off, nothing changes what Maps gets and nothing is written`() {
        settings.consumptionLearning = false
        assertNull(ConsumptionLearning.learned(context))
        assertNull(ConsumptionLearning.tripHeader(context))
        ConsumptionLearning.onTripEnd(context, drive(town(40) + motorway(20)))
        assertFalse(File(dir, "state.json").exists())
        assertFalse(File(dir, "journal.json").exists())
        // On, but without the battery for Maps: off too.
        settings.consumptionLearning = true
        settings.batteryForGoogleMaps = false
        assertNull(ConsumptionLearning.tripHeader(context))
    }

    @Test fun `the first trips are only observed, Maps getting today's model, then the corrections go out`() {
        val header = ConsumptionLearning.tripHeader(context)!!
        assertFalse(header.getBoolean("applied"))
        val offsets = header.getJSONArray("offsets")
        for (k in 0 until ConsumptionLearner.N) assertEquals(ConsumptionLearner.TODAY[k], offsets.getDouble(k), 1e-12)
        assertEquals(0.02, header.getDouble("margin"), 1e-12)
        for (n in 1 until ConsumptionLearner.WARMUP) {
            ConsumptionLearning.onTripEnd(context, trip())
            assertNull("trip $n", ConsumptionLearning.learned(context))
        }
        ConsumptionLearning.onTripEnd(context, trip())
        val s = ConsumptionLearning.snapshot(context)
        assertEquals(ConsumptionLearner.WARMUP, s.learned)
        val learned = ConsumptionLearning.learned(context)!!
        assertEquals(exp(s.theta[ConsumptionLearner.AIR]), learned.air.toDouble(), 1e-6)
        assertEquals(0.02f, learned.margin, 1e-6f)
        assertEquals(exp(s.theta[ConsumptionLearner.RESERVE]) * 1.02, learned.reserve.toDouble(), 1e-6)
        assertEquals(1f, learned.live, 0f)
        assertTrue(ConsumptionLearning.tripHeader(context)!!.getBoolean("applied"))
        // The reserve held back from Maps follows.
        assertEquals(Math.round(1_000 * learned.reserve), ConsumptionLearning.reserveWh(1_000, learned))
        assertEquals(1_000, ConsumptionLearning.reserveWh(1_000, null))
        // The journal: one line per trip, with Maps' gap at arrival with and without the learning.
        val entries = ConsumptionLearning.entries(context)
        assertEquals(ConsumptionLearner.WARMUP, entries.size)
        val first = entries.first()
        assertEquals(ConsumptionLearning.Outcome.LEARNED, first.outcome)
        assertEquals(2, first.bands)
        // Maps forecast 10.1 kWh for 10.2 used: 0.2 % of the battery too few.
        assertEquals((10_100.0 - 10_200.0) / GuidedTrips.CAPACITY_WH * 100, first.gapPercent!!, 0.02)
        assertEquals(first.gapPercent!!, first.gapWithoutPercent!!, 1e-9)
        assertEquals(60.0, first.km, 0.2)
    }

    @Test fun `the state and the journal come back after a restart`() {
        learnTrips(7)
        val before = ConsumptionLearning.snapshot(context)
        val entries = ConsumptionLearning.entries(context).map { it.toJson().toString() }
        assertTrue(File(dir, "state.json").exists() && File(dir, "journal.json").exists())
        ConsumptionLearning.forget()
        val after = ConsumptionLearning.snapshot(context)
        assertArrayEquals(before.theta, after.theta, 0.0)
        for (i in 0 until ConsumptionLearner.N) assertArrayEquals(before.p[i], after.p[i], 0.0)
        assertEquals(before.learned, after.learned)
        assertEquals(before.km, after.km, 1e-9)
        assertEquals(entries, ConsumptionLearning.entries(context).map { it.toJson().toString() })
        // No file left half written.
        assertEquals(setOf("state.json", "journal.json"), dir.list()!!.toSet())
    }

    @Test fun `the state reads back as it was, and a damaged one does not read`() {
        val s = ConsumptionLearner.State()
        repeat(7) { i ->
            ConsumptionLearner.learn(s, listOf(ConsumptionLearner.Measurement(1e4, 1e4 * (1 + 0.01 * i), doubleArrayOf(0.5, 0.05, 0.3, 0.1, 0.0, 0.05))),
                DoubleArray(6), GuidedTrips.CAPACITY_WH)
        }
        s.km = 321.5
        s.lastDay = "2026-12-14"
        s.capacityWh = GuidedTrips.CAPACITY_WH
        s.variant = "Standard 51 kWh"
        s.paceHabit = 1.08
        s.paceTrips = 3
        s.stamp = 4
        val text = ConsumptionLearner.toJson(s).toString()
        val back = ConsumptionLearner.fromJson(JSONObject(text))!!
        assertArrayEquals(s.theta, back.theta, 0.0)
        assertEquals(text, ConsumptionLearner.toJson(back).toString())
        assertNull(ConsumptionLearner.fromJson(JSONObject("{}")))
        assertNull(ConsumptionLearner.fromJson(JSONObject(text.replace("\"theta\":[", "\"theta\":[0,"))))
        // An uncertainty that is not one: a correlation beyond 1.
        val p = ConsumptionLearner.toJson(s).getJSONArray("p")
        p.getJSONArray(0).put(1, 1.0)
        p.getJSONArray(1).put(0, 1.0)
        assertNull(ConsumptionLearner.fromJson(ConsumptionLearner.toJson(s).put("p", p)))
        // Out of bounds on disk: brought back within them.
        val far = ConsumptionLearner.toJson(s).put("theta", org.json.JSONArray().apply { repeat(6) { put(5.0) } })
        val k = ConsumptionLearner.fromJson(far)!!
        for (i in 0 until 6) assertEquals(ln(ConsumptionLearner.HIGH[i]), k.theta[i], 1e-12)
    }

    @Test fun `damaged files start the learning again, and are written whole after the next trip`() {
        learnTrips(2)
        File(dir, "state.json").writeText("{\"theta\":[1,2")
        File(dir, "journal.json").writeText("[{\"out\":")
        ConsumptionLearning.forget()
        assertEquals(0, ConsumptionLearning.snapshot(context).learned)
        assertTrue(ConsumptionLearning.entries(context).isEmpty())
        learnTrips(1)
        assertEquals(1, ConsumptionLearner.fromJson(JSONObject(File(dir, "state.json").readText()))!!.learned)
        assertEquals(1, org.json.JSONArray(File(dir, "journal.json").readText()).length())
    }

    @Test fun `a trip during which the option or the margin changed teaches nothing`() {
        val t = trip()
        settings.consumptionMarginPercent = 3
        ConsumptionLearning.onSettingsChanged(context)
        ConsumptionLearning.onTripEnd(context, t)
        assertEquals(ConsumptionLearning.Outcome.CHANGED, ConsumptionLearning.entries(context).last().outcome)
        assertEquals(0, ConsumptionLearning.snapshot(context).learned)
        // A trip started before the option: no header, nothing at all.
        ConsumptionLearning.onTripEnd(context, drive(town(40) + motorway(20)))
        assertEquals(1, ConsumptionLearning.entries(context).size)
        // The next one learns, with the new margin.
        ConsumptionLearning.onTripEnd(context, trip())
        assertEquals(1, ConsumptionLearning.snapshot(context).learned)
        assertEquals(0.03, ConsumptionLearning.tripHeader(context)!!.getDouble("margin"), 1e-12)
    }

    @Test fun `with test values on, Maps gets them alone and the trip is left aside`() {
        learnTrips(ConsumptionLearner.WARMUP)
        assertNotNull(ConsumptionLearning.learned(context))
        Mg4MapsEnergyModel.test = Mg4MapsEnergyModel.TestOverrides(aScale = 1.1f)
        assertNull(ConsumptionLearning.learned(context))
        assertFalse(ConsumptionLearning.tripHeader(context)!!.getBoolean("applied"))
        val t = trip().also { it.header.put(ConsumptionLearning.TEST_VALUES, true) }
        ConsumptionLearning.onTripEnd(context, t)
        assertEquals("test_values", ConsumptionLearning.entries(context).last().outcome)
        assertEquals(ConsumptionLearner.WARMUP, ConsumptionLearning.snapshot(context).learned)
    }

    @Test fun `frozen, the corrections stay as they are until learning resumes`() {
        learnTrips(6)
        val theta = ConsumptionLearning.snapshot(context).theta
        ConsumptionLearning.freeze(context, true)
        ConsumptionLearning.onTripEnd(context, trip())
        assertEquals(ConsumptionLearning.Outcome.FROZEN, ConsumptionLearning.entries(context).last().outcome)
        assertArrayEquals(theta, ConsumptionLearning.snapshot(context).theta, 0.0)
        // Still sent while frozen.
        assertNotNull(ConsumptionLearning.learned(context))
        ConsumptionLearning.freeze(context, false)
        ConsumptionLearning.onTripEnd(context, trip())
        assertEquals(ConsumptionLearning.Outcome.LEARNED, ConsumptionLearning.entries(context).last().outcome)
    }

    @Test fun `a reset starts from nothing, and a trip under way then teaches nothing`() {
        learnTrips(6)
        val stamp = ConsumptionLearning.snapshot(context).stamp
        val under = trip()
        ConsumptionLearning.reset(context)
        val s = ConsumptionLearning.snapshot(context)
        assertEquals(0, s.learned)
        assertArrayEquals(DoubleArray(ConsumptionLearner.N), s.theta, 0.0)
        assertEquals(stamp + 1, s.stamp)
        assertTrue(ConsumptionLearning.entries(context).isEmpty())
        assertNull(ConsumptionLearning.learned(context))
        ConsumptionLearning.onTripEnd(context, under)
        assertEquals(ConsumptionLearning.Outcome.CHANGED, ConsumptionLearning.entries(context).last().outcome)
        // And after a restart, still reset.
        ConsumptionLearning.forget()
        assertEquals(0, ConsumptionLearning.snapshot(context).learned)
    }

    @Test fun `another version of the car starts again, a new capacity reopens the uncertainty`() {
        learnTrips(6)
        val sigma = ConsumptionLearning.snapshot(context).sigma(ConsumptionLearner.AIR)
        ConsumptionLearning.onTripEnd(context, trip(capacityKwh = 50.0))
        assertEquals("capacity", ConsumptionLearning.entries(context).last().note)
        assertTrue(ConsumptionLearning.snapshot(context).sigma(ConsumptionLearner.AIR) > sigma)
        ConsumptionLearning.onTripEnd(context, trip(capacityKwh = 50.0, version = Mg4Variant.LONG_RANGE.label))
        assertEquals("variant", ConsumptionLearning.entries(context).last().note)
        assertEquals(1, ConsumptionLearning.snapshot(context).learned)
        assertNull(ConsumptionLearning.learned(context))
    }

    @Test fun `the journal keeps the last 100 trips, the accuracy the last 20 measured`() {
        learnTrips(ConsumptionLearning.JOURNAL_SIZE + 3)
        assertEquals(ConsumptionLearning.JOURNAL_SIZE, ConsumptionLearning.entries(context).size)
        fun entry(out: String, gap: Double?, without: Double? = gap) =
            ConsumptionLearning.Entry(null, 30.0, 0.3, 10.0, true, false, out, 2, gap, without, null, null)
        assertNull(ConsumptionLearning.accuracy(listOf(entry("short", null), entry("changed", 1.0))))
        val list = List(25) { entry(ConsumptionLearning.Outcome.LEARNED, if (it < 5) 10.0 else 1.0, 2.0) } + entry("outlier", 50.0)
        val (mean, without) = ConsumptionLearning.accuracy(list)!!
        assertEquals(1.0, mean, 1e-9)
        assertEquals(2.0, without!!, 1e-9)
        // A trip without the estimate leaves the comparison out.
        assertNull(ConsumptionLearning.accuracy(list + entry(ConsumptionLearning.Outcome.HALF, 1.0, null))!!.second)
        // An entry reads back as it was written.
        val e = entry(ConsumptionLearning.Outcome.HALF, -0.42, 0.37)
        assertEquals(e.toJson().toString(), ConsumptionLearning.Entry.fromJson(JSONObject(e.toJson().toString()))!!.toJson().toString())
        assertNull(ConsumptionLearning.Entry.fromJson(JSONObject("{\"km\":3}")))
    }
}
