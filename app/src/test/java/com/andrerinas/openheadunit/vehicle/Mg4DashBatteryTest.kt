package com.andrerinas.openheadunit.vehicle

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.Config

// The parser needs Android's XmlPullParser and org.json; no TLS involved.
@ConscryptMode(ConscryptMode.Mode.OFF)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [33], manifest = Config.NONE)
class Mg4DashBatteryTest {

    private val now = 1_800_000_000_000L
    private val day = 24 * 3600_000L

    private fun prefs(model: Int?, samples: String?) = buildString {
        append("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n")
        append("    <float name=\"battery_kwh\" value=\"49.0\" />\n")
        if (model != null) append("    <int name=\"battery_model\" value=\"$model\" />\n")
        if (samples != null) {
            append("    <string name=\"cap_samples\">")
            append(samples.replace("\"", "&quot;"))
            append("</string>\n")
        }
        append("    <boolean name=\"vertical_dock\" value=\"true\" />\n</map>\n")
    }.byteInputStream()

    private fun sample(daysAgo: Int, kwh: Double, drop: Int) =
        """{"t":${now - daysAgo * day},"k":$kwh,"d":$drop,"m":120.0}"""

    @Test
    fun `MG4 Dash's measurement is the median weighted by charge drop, as MG4 Dash shows it`() {
        // Half of the 50 points of drop is passed within the 48 kWh sample.
        val samples = "[${sample(3, 47.0, 20)},${sample(10, 48.0, 30)}]"
        val r = Mg4DashBattery.parse(prefs(51, samples), now)!!
        assertEquals(51, r.pack)
        assertTrue(r.packChosen)
        assertEquals(48f, r.measuredKwh!!, 0.001f)
    }

    /** #94: one sample far off moved the average (51.1 kWh) but not MG4 Dash's median (49.4 kWh). */
    @Test
    fun `a sample far off does not move the measurement`() {
        val samples = "[${sample(2, 49.0, 15)},${sample(4, 49.4, 15)},${sample(6, 49.8, 15)},${sample(8, 60.0, 15)}]"
        assertEquals(49.6f, Mg4DashBattery.parse(prefs(64, samples), now)!!.measuredKwh!!, 0.001f)
        assertEquals(49.4f, BatteryCapacityMeter.weightedMedian(listOf(49f to 15.0, 49.4f to 15.0, 60f to 15.0))!!, 0.001f)
        assertEquals(null, BatteryCapacityMeter.weightedMedian(emptyList()))
    }

    @Test
    fun `without a chosen battery the nearest one to the measurement is used`() {
        val r = Mg4DashBattery.parse(prefs(null, "[${sample(2, 60.0, 25)}]"), now)!!
        assertEquals(64, r.pack)
        assertFalse(r.packChosen)
    }

    @Test
    fun `samples older than 30 days are left out while recent ones exist`() {
        val samples = "[${sample(60, 40.0, 20)},${sample(5, 47.0, 20)}]"
        assertEquals(47f, Mg4DashBattery.parse(prefs(51, samples), now)!!.measuredKwh!!, 0.001f)
        val old = "[${sample(60, 40.0, 20)},${sample(45, 42.0, 20)}]"
        assertEquals(41f, Mg4DashBattery.parse(prefs(51, old), now)!!.measuredKwh!!, 0.001f)
    }

    @Test
    fun `a chosen battery without measurement gives no capacity`() {
        val r = Mg4DashBattery.parse(prefs(77, null), now)!!
        assertEquals(77, r.pack)
        assertNull(r.measuredKwh)
    }

    @Test
    fun `nothing known gives no reading`() {
        assertNull(Mg4DashBattery.parse(prefs(null, null), now))
        assertNull(Mg4DashBattery.parse(prefs(null, "[]"), now))
        assertNull(Mg4DashBattery.parse(prefs(null, "not json"), now))
    }

    @Test
    fun `a reset in MG4 Dash is seen when its newest sample is gone`() {
        val before = listOf(now - 2 * day, now - day)
        // Nothing seen yet: a first reading is not a reset.
        assertFalse(BatteryCapacityMeter.dashWasReset(0L, before))
        // New samples added, or old ones dropped: the newest seen is still there.
        assertFalse(BatteryCapacityMeter.dashWasReset(now - day, before + now))
        assertFalse(BatteryCapacityMeter.dashWasReset(now - day, listOf(now - day, now)))
        // Reset: the list is gone, or started again with one new sample.
        assertTrue(BatteryCapacityMeter.dashWasReset(now - day, emptyList()))
        assertTrue(BatteryCapacityMeter.dashWasReset(now - day, listOf(now)))
        // An older copy, read late by another thread or restored from a backup, is not a reset.
        assertFalse(BatteryCapacityMeter.dashWasReset(now - day, listOf(now - 2 * day)))
        assertFalse(BatteryCapacityMeter.dashWasReset(now - day, listOf(now - 2 * day, now)))
    }

    @Test
    fun `an unreadable or odd sample list is not a reset`() {
        assertNull(Mg4DashBattery.sampleTimes("not json"))
        assertEquals(emptyList<Long>(), Mg4DashBattery.sampleTimes(null))
        assertEquals(emptyList<Long>(), Mg4DashBattery.sampleTimes("[]"))
        // An entry without a value or with no drop keeps its date.
        assertEquals(listOf(1L, 2L), Mg4DashBattery.sampleTimes("""[{"t":1,"k":60,"d":0},{"t":2}]"""))
    }

    /** MG4 Dash rewrites its whole file: read meanwhile it is empty or cut short, which says nothing. */
    @Test
    fun `an empty or cut settings file is no answer, a whole file without samples is`() {
        val whole = prefs(64, "[${sample(2, 60.0, 25)}]").bufferedReader().readText()
        assertNull(Mg4DashBattery.parseRaw("".byteInputStream()))
        // Cut between two entries, before the samples: no error from the parser, still no answer.
        val beforeSamples = whole.substring(0, whole.indexOf("    <string name=\"cap_samples\""))
        assertNull(Mg4DashBattery.parseRaw(beforeSamples.byteInputStream()))
        assertNull(Mg4DashBattery.parse(beforeSamples.byteInputStream(), now))
        // Cut inside the samples, or just before the closing tag.
        assertNull(Mg4DashBattery.parseRaw(whole.substring(0, whole.indexOf("&quot;k&quot;")).byteInputStream()))
        assertNull(Mg4DashBattery.parseRaw(whole.substring(0, whole.indexOf("</map>")).byteInputStream()))
        // The whole file reads, with or without samples (none after MG4 Dash's reset).
        assertEquals(64, Mg4DashBattery.parseRaw(whole.byteInputStream())!!.first)
        assertEquals(64 to null, Mg4DashBattery.parseRaw(prefs(64, null)))
    }
}
