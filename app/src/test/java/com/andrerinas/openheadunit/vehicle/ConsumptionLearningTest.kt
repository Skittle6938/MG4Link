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

    @Test fun `another version of the car read once is left aside, twice in a row starts again, a new capacity reopens the uncertainty`() {
        learnTrips(6)
        val sigma = ConsumptionLearning.snapshot(context).sigma(ConsumptionLearner.AIR)
        ConsumptionLearning.onTripEnd(context, trip(capacityKwh = 50.0))
        assertEquals(ConsumptionLearning.Note.CAPACITY, ConsumptionLearning.entries(context).last().note)
        assertTrue(ConsumptionLearning.snapshot(context).sigma(ConsumptionLearner.AIR) > sigma)
        val kept = ConsumptionLearning.snapshot(context)
        // Once, as a capacity misread at the start would say: left aside, nothing learned, reopened or forgotten.
        ConsumptionLearning.onTripEnd(context, trip(capacityKwh = 50.0, version = Mg4Variant.LONG_RANGE.label))
        assertEquals(ConsumptionLearning.Outcome.OTHER_VERSION, ConsumptionLearning.entries(context).last().outcome)
        val aside = ConsumptionLearning.snapshot(context)
        assertEquals(7, aside.learned)
        assertArrayEquals(kept.theta, aside.theta, 0.0)
        assertEquals(kept.sigma(ConsumptionLearner.AIR), aside.sigma(ConsumptionLearner.AIR), 0.0)
        assertEquals("standard", aside.variant)
        // This car again: the other version is forgotten, and once more is left aside again.
        ConsumptionLearning.onTripEnd(context, trip(capacityKwh = 50.0))
        assertEquals(8, ConsumptionLearning.snapshot(context).learned)
        ConsumptionLearning.onTripEnd(context, trip(capacityKwh = 50.0, version = Mg4Variant.LONG_RANGE.label))
        assertEquals(ConsumptionLearning.Outcome.OTHER_VERSION, ConsumptionLearning.entries(context).last().outcome)
        // Twice in a row: what was learned does not apply to it; it starts again, with a journal of its own.
        ConsumptionLearning.onTripEnd(context, trip(capacityKwh = 50.0, version = Mg4Variant.LONG_RANGE.label))
        val entries = ConsumptionLearning.entries(context)
        assertEquals(1, entries.size)
        assertEquals(ConsumptionLearning.Note.VARIANT, entries.last().note)
        assertEquals(ConsumptionLearning.Outcome.LEARNED, entries.last().outcome)
        val again = ConsumptionLearning.snapshot(context)
        assertEquals(1, again.learned)
        assertEquals("long_range", again.variant)
        assertNull(again.otherVariant)
        assertNull(ConsumptionLearning.learned(context))
    }

    @Test fun `a trip read again after a cut of the power teaches nothing more`() {
        val t = trip()
        ConsumptionLearning.onTripEnd(context, t)
        val once = ConsumptionLearning.snapshot(context)
        // The car went off after the learning, before the trip was put away: read again at the next start.
        ConsumptionLearning.forget()
        ConsumptionLearning.onTripEnd(context, TripLog.fromJson(JSONObject(t.toJson().toString())))
        val s = ConsumptionLearning.snapshot(context)
        assertEquals(1, s.learned)
        assertArrayEquals(once.theta, s.theta, 0.0)
        assertEquals(once.km, s.km, 0.0)
        assertEquals(1, ConsumptionLearning.entries(context).size)
        // Another trip still teaches.
        ConsumptionLearning.onTripEnd(context, trip())
        assertEquals(2, ConsumptionLearning.snapshot(context).learned)
    }

    @Test fun `an unreadable state is set aside and noted, its copy read when it is left alone`() {
        learnTrips(2)
        // The power cut between the copy written and its renaming: the copy alone is read.
        assertTrue(File(dir, "state.json").renameTo(File(dir, "state.json.tmp")))
        ConsumptionLearning.forget()
        assertEquals(2, ConsumptionLearning.snapshot(context).learned)
        learnTrips(1)
        assertEquals(setOf("state.json", "journal.json"), dir.list()!!.toSet())
        // Damaged: set aside, never written over, and the journal's next trip says so.
        File(dir, "state.json").writeText("{\"theta\":[1,2")
        ConsumptionLearning.forget()
        assertEquals(0, ConsumptionLearning.snapshot(context).learned)
        learnTrips(1)
        assertEquals(ConsumptionLearning.Note.UNREADABLE, ConsumptionLearning.entries(context).last().note)
        assertEquals("{\"theta\":[1,2", File(dir, "state.json.bad").readText())
        assertEquals(1, ConsumptionLearning.snapshot(context).learned)
        learnTrips(1)
        assertNull(ConsumptionLearning.entries(context).last().note)
    }

    @Test fun `the model is sent again when a trip changed the corrections sent`() {
        repeat(ConsumptionLearner.WARMUP - 1) { assertFalse(ConsumptionLearning.onTripEnd(context, trip())) }
        // The fifth trip ends the observation: the corrections are sent from now on.
        assertTrue(ConsumptionLearning.onTripEnd(context, trip()))
        assertTrue(ConsumptionLearning.onTripEnd(context, trip()))
        ConsumptionLearning.freeze(context, true)
        assertFalse(ConsumptionLearning.onTripEnd(context, trip()))
        settings.consumptionLearning = false
        assertFalse(ConsumptionLearning.onTripEnd(context, trip()))
    }

    @Test fun `the margin changes nothing sent while the first trips are observed`() {
        val t = trip()
        settings.consumptionMarginPercent = 4
        ConsumptionLearning.onSettingsChanged(context, margin = true)
        ConsumptionLearning.onTripEnd(context, t)
        assertEquals(ConsumptionLearning.Outcome.LEARNED, ConsumptionLearning.entries(context).last().outcome)
        learnTrips(ConsumptionLearner.WARMUP)
        // Sent now: a trip under way would see it change.
        val stamp = ConsumptionLearning.snapshot(context).stamp
        ConsumptionLearning.onSettingsChanged(context, margin = true)
        assertEquals(stamp + 1, ConsumptionLearning.snapshot(context).stamp)
    }

    @Test fun `the distance, the fast roads and the temperatures learned are kept, and start again with another car`() {
        learnTrips(3)
        val s = ConsumptionLearning.snapshot(context)
        assertEquals(180.0, s.km, 1.0)
        // 40 of each 60 km on the motorway.
        assertEquals(120.0, s.fastKm, 1.0)
        assertEquals(10.0, s.tempMin!!, 0.0)
        assertEquals(10.0, s.tempMax!!, 0.0)
        ConsumptionLearning.onTripEnd(context, trip(version = Mg4Variant.LONG_RANGE.label))
        assertEquals(180.0, ConsumptionLearning.snapshot(context).km, 1.0)
        ConsumptionLearning.onTripEnd(context, trip(version = Mg4Variant.LONG_RANGE.label))
        val again = ConsumptionLearning.snapshot(context)
        assertEquals(1, again.learned)
        assertEquals(60.0, again.km, 1.0)
        assertEquals(40.0, again.fastKm, 1.0)
    }

    @Test fun `the export holds the car, the corrections and what taught them, and nothing personal`() {
        learnTrips(ConsumptionLearner.WARMUP + 2)
        val battery = BatteryCapacityResolver.Resolved(49f, BatteryCapacityResolver.Source.CAR, 51, 96.5f,
            BatteryCapacityResolver.Source.MEASURED, 47.3f)
        val s = ConsumptionLearning.snapshot(context)
        val e = ConsumptionExport.build(s, ConsumptionLearning.entries(context), ConsumptionExport.Car("SWI69_R45", "EH32", 16, battery),
            2, "FR", "2026-12", "2.3.1-test")
        assertEquals(ConsumptionExport.FORMAT, e.getInt("format"))
        assertEquals("2.3.1-test", e.getString("app"))
        assertEquals("FR", e.getString("country"))
        assertEquals("2026-12", e.getString("month"))
        val car = e.getJSONObject("car")
        assertEquals("SWI69_R45", car.getString("firmware"))
        assertEquals("EH32", car.getString("model"))
        assertEquals("standard", car.getString("version"))
        assertEquals(16, car.getInt("batteryCode"))
        assertEquals(51, car.getInt("pack"))
        assertEquals(49.0, car.getDouble("netKwh"), 1e-9)
        assertEquals(47.3, car.getDouble("measuredKwh"), 1e-9)
        assertEquals(96.5, car.getDouble("soh"), 1e-9)
        assertEquals("measured", car.getString("sohSource"))
        assertFalse(car.getBoolean("heatPump"))
        assertEquals(Mg4MapsEnergyModel.massKg(Mg4Variant.STANDARD), car.getInt("massKg"))
        val learning = e.getJSONObject("learning")
        assertEquals("active", learning.getString("state"))
        assertEquals(2, learning.getInt("margin"))
        assertEquals(7, learning.getInt("trips"))
        assertEquals(420, learning.getInt("km"))
        assertEquals(280, learning.getInt("km90"))
        assertEquals(10.0, learning.getJSONArray("tempC").getDouble(0), 0.0)
        assertEquals(10.0, learning.getJSONArray("tempC").getDouble(1), 0.0)
        assertEquals(45.9, learning.getDouble("sentKwh"), 1e-9)
        val k = learning.getJSONObject("coefficients")
        assertEquals(ConsumptionExport.NAMES.toSet(), k.keys().asSequence().toSet())
        val air = k.getJSONObject("air")
        assertEquals(exp(s.theta[ConsumptionLearner.AIR]), air.getDouble("x"), 0.001)
        assertEquals(s.sigma(ConsumptionLearner.AIR), air.getDouble("sd"), 0.001)
        assertEquals(s.informed[ConsumptionLearner.AIR], air.getInt("trips"))
        assertEquals(0.0097 * exp(s.theta[ConsumptionLearner.ROLLING]), learning.getDouble("crr"), 1e-5)
        assertEquals(2 * 0.424 * exp(s.theta[ConsumptionLearner.AIR]) / 1.225, learning.getDouble("cdA"), 0.001)
        assertEquals(7, e.getJSONObject("maps").getInt("trips"))
        assertEquals(7, e.getJSONObject("journal").getInt("learned"))
        // Small enough for the QR code, and no date finer than the month.
        val text = e.toString()
        assertTrue("${text.length} characters", text.length < ConsumptionExport.MAX_CHARS)
        assertFalse(Regex("\\d{4}-\\d{2}-\\d{2}").containsMatchIn(text))
    }

    @Test fun `the export of a car learned for long still fits a QR code read off the screen`() {
        val s = ConsumptionLearner.State()
        // Every figure at its longest.
        for (k in 0 until ConsumptionLearner.N) s.theta[k] = -0.123456789
        s.informed.fill(999)
        s.learned = 9_999
        s.rejected = 9_999
        s.km = 999_999.0
        s.fastKm = 999_999.0
        s.tempMin = -25.5
        s.tempMax = -15.5
        s.paceHabit = 1.234567
        s.capacityWh = 72_456
        s.variant = Mg4Variant.EXTENDED_RANGE.key
        s.check = true
        val outcomes = listOf(ConsumptionLearning.Outcome.LEARNED, ConsumptionLearning.Outcome.HALF, ConsumptionLearning.Outcome.OUTLIER,
            ConsumptionLearning.Outcome.FROZEN, ConsumptionLearning.Outcome.CHANGED, ConsumptionLearning.Outcome.OTHER_VERSION) +
            ConsumptionTrip.Skip.entries.map { it.name.lowercase() }
        val entries = List(ConsumptionLearning.JOURNAL_SIZE) { i ->
            ConsumptionLearning.Entry(null, 99.9, 0.5, -25.5, true, true, outcomes[i % outcomes.size], 3, -12.345, -12.345, null, null)
        }
        val battery = BatteryCapacityResolver.Resolved(72.5f, BatteryCapacityResolver.Source.MANUAL, 77, 100f,
            BatteryCapacityResolver.Source.MEASURED, 70.25f)
        // And the other apps' learning, at its longest too.
        val o = ConsumptionLearner.State(learned = 9_999, km = 999_999.0, frozen = true, paceHabit = 1.234567)
        o.theta.fill(-0.123456789)
        val other = ConsumptionExport.Other(o, entries, OwnLearning.Mix(DoubleArray(3) { 2.987654321 }, IntArray(3) { 9_999 }), 5)
        val car = ConsumptionExport.Car("SWI69-29958-1100R45", "EH32_CR EUUK", 255, battery)
        val text = ConsumptionExport.build(s, entries, car, 5, "FR", "2026-12", "2.3.10-beta100", other).toString()
        assertTrue("${text.length} characters", text.length < ConsumptionExport.MAX_CHARS)
        // Version 22 at most: 3 pixels per module in the export's QR code on the car's screen.
        assertTrue(com.andrerinas.openheadunit.utils.QrCodeGenerator.modules(text) <= 105)
        // Beside a learning for Maps of a usual size, the other apps' keeps its coefficients and
        // its speed mix at least: its other figures go first.
        val usual = ConsumptionLearner.State(learned = 25, km = 1_234.0, capacityWh = 49_000, variant = Mg4Variant.STANDARD.key)
        val both = org.json.JSONObject(ConsumptionExport.build(usual, entries.take(30), car, 2, "FR", "2026-12", "2.3.10-beta100", other).toString())
        assertTrue("${both.toString().length} characters", both.toString().length < ConsumptionExport.MAX_CHARS)
        val block = both.getJSONObject("other")
        assertEquals(ConsumptionLearner.N, block.getJSONArray("x").length())
        assertEquals(exp(-0.123456789), block.getJSONArray("x").getDouble(0), 0.01)
        assertEquals(2.99, block.getJSONArray("mix").getDouble(1), 0.001)
    }

    @Test fun `the export of a learning not started yet, read from the head unit`() {
        val e = ConsumptionExport.collect(context)
        assertTrue(e.getString("app").isNotEmpty())
        assertEquals("observing", e.getJSONObject("learning").getString("state"))
        assertEquals(0, e.getJSONObject("learning").getInt("trips"))
        assertFalse(e.has("maps") || e.has("journal"))
        // No car in the tests: nothing read from it.
        assertFalse(e.getJSONObject("car").has("batteryCode") || e.getJSONObject("car").has("version"))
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
