package com.andrerinas.openheadunit.vehicle

import com.andrerinas.openheadunit.vehicle.BatteryVoltage.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The voltage rule shared with MG4 Dash, on the 60 real readings of the shared plan (10 Dec 2026). */
class BatteryVoltageTest {

    private data class Row(val ticket: String, val percent: Float, val volts: Float, val amps: Float, val state: Int, val expected: Int?)

    private val rows: List<Row> by lazy {
        val text = javaClass.classLoader!!.getResource("battery/voltage-readings.csv")!!.readText()
        text.lines().drop(1).filter { it.isNotBlank() }.map { line ->
            val c = line.split(',')
            Row(c[2], c[4].toFloat(), c[5].toFloat(), c[6].toFloat(), c[7].toInt(), c[9].toIntOrNull())
        }
    }

    private fun verdict(r: Row) = BatteryVoltage.classify(r.percent, r.volts, r.amps, plugged = r.state != 0)

    @Test fun theFileHasTheSixtyReadings() {
        assertEquals(60, rows.size)
    }

    @Test fun noReadingIsClassedWrong() {
        for (r in rows) {
            val v = verdict(r)
            when (r.expected) {
                51 -> assertTrue("${r.ticket}: $v", v == Verdict.LFP_51 || v == Verdict.NONE)
                64 -> assertTrue("${r.ticket}: $v", v == Verdict.NMC_64 || v == Verdict.NMC || v == Verdict.NONE)
                77 -> assertTrue("${r.ticket}: $v", v == Verdict.NMC_77 || v == Verdict.NMC || v == Verdict.NONE)
                else -> assertTrue("${r.ticket}: $v", v == Verdict.NONE || v == Verdict.NMC)
            }
        }
    }

    @Test fun theReadingsDecideAsThePlanSays() {
        fun count(pack: Int, vararg verdicts: Verdict) = rows.count { it.expected == pack && verdict(it) in verdicts }
        assertEquals(8, count(51, Verdict.LFP_51))
        assertEquals(9, count(64, Verdict.NMC_64))
        assertEquals(15, count(64, Verdict.NMC))
        assertEquals(4, count(77, Verdict.NMC_77))
    }

    @Test fun nothingWhileChargingOrMissing() {
        assertEquals(Verdict.NONE, BatteryVoltage.classify(50f, 342f, 1f, plugged = true))
        assertEquals(Verdict.NONE, BatteryVoltage.classify(null, 342f, 1f, false))
        assertEquals(Verdict.NONE, BatteryVoltage.classify(50f, null, 1f, false))
        assertEquals(Verdict.NONE, BatteryVoltage.classify(50f, 342f, null, false))
        assertEquals(Verdict.NONE, BatteryVoltage.classify(50f, 240f, 1f, false))
        assertEquals(Verdict.NONE, BatteryVoltage.classify(Float.NaN, 342f, 1f, false))
    }

    @Test fun outOfRangeOrStrongCurrentSaysNothing() {
        assertEquals(Verdict.NONE, BatteryVoltage.classify(14f, 342f, 1f, false))
        assertEquals(Verdict.NONE, BatteryVoltage.classify(91f, 342f, 1f, false))
        assertEquals(Verdict.NONE, BatteryVoltage.classify(50f, 342f, 30f, false))
        assertEquals(Verdict.NONE, BatteryVoltage.classify(50f, 342f, -30f, false))
    }

    @Test fun theGreyZonesSayNothing() {
        assertEquals(Verdict.NONE, BatteryVoltage.classify(50f, 360f, 1f, false))
        assertEquals(Verdict.LFP_51, BatteryVoltage.classify(50f, 357.9f, 1f, false))
        assertEquals(Verdict.NMC, BatteryVoltage.classify(50f, 364f, 1f, false))
        val base = BatteryVoltage.volts64(78f)
        assertEquals(Verdict.NMC_64, BatteryVoltage.classify(78f, base + 6f, 1f, false))
        assertEquals(Verdict.NMC, BatteryVoltage.classify(78f, base + 8f, 1f, false))
        assertEquals(Verdict.NMC_77, BatteryVoltage.classify(78f, base + 11f, 1f, false))
        // Size only between 70 and 85 % and under 10 A.
        assertEquals(Verdict.NMC, BatteryVoltage.classify(78f, base + 15f, 12f, false))
        assertEquals(Verdict.NMC, BatteryVoltage.classify(60f, 430f, 1f, false))
    }

    @Test fun invalidValuesAreLeftOut() {
        assertEquals(Verdict.NONE, BatteryVoltage.classify(82.3f, 342f, 1f, false))
        assertEquals(Verdict.NONE, BatteryVoltage.classify(50f, 342f, 511.5f, false))
        assertEquals(Verdict.NONE, BatteryVoltage.classify(50f, 299f, 1f, false))
        assertEquals(Verdict.NONE, BatteryVoltage.classify(50f, 461f, 1f, false))
        assertEquals(Verdict.NONE, BatteryVoltage.classify(50f, 400f, Float.POSITIVE_INFINITY, false))
    }

    @Test fun the51OnlyNearRest() {
        assertEquals(Verdict.NONE, BatteryVoltage.classify(20f, 350f, 25f, false))
        assertEquals(Verdict.LFP_51, BatteryVoltage.classify(20f, 350f, 8f, false))
        assertEquals(Verdict.NMC, BatteryVoltage.classify(20f, 370f, 25f, false))
    }

    @Test fun aGapOutOfBoundsHasNoSize() {
        val base = BatteryVoltage.volts64(78f)
        assertEquals(Verdict.NMC_64, BatteryVoltage.classify(78f, base - 8f, 1f, false))
        assertEquals(Verdict.NMC, BatteryVoltage.classify(78f, base - 12f, 1f, false))
        assertEquals(Verdict.NMC_77, BatteryVoltage.classify(78f, base + 25f, 1f, false))
        assertEquals(Verdict.NMC, BatteryVoltage.classify(78f, base + 30f, 1f, false))
    }

    @Test fun lfpNmcLfpLfpDecidesNothing() {
        val d = BatteryVoltage.Detector()
        assertNull(d.reading(Verdict.LFP_51, 0))
        assertNull(d.reading(Verdict.NMC, 20_000))
        assertNull(d.reading(Verdict.LFP_51, 40_000))
        assertNull(d.reading(Verdict.LFP_51, 60_000))
    }

    @Test fun aDecided51TakesBackNmcSeen() {
        val d = BatteryVoltage.Detector()
        d.reading(Verdict.NMC, 0); d.reading(Verdict.NMC, 20_000); d.reading(Verdict.NMC, 40_000)
        assertTrue(d.nmcSeen)
        d.reading(Verdict.LFP_51, 60_000); d.reading(Verdict.LFP_51, 80_000)
        assertEquals(51, d.reading(Verdict.LFP_51, 100_000))
        assertFalse(d.nmcSeen)
    }

    @Test fun theCurveGoesThroughItsPoints() {
        assertEquals(369.5f, BatteryVoltage.volts64(10f), 0.01f)
        assertEquals(403.5f, BatteryVoltage.volts64(70.7f), 0.01f)
        assertEquals(406f, BatteryVoltage.volts64(72.75f), 0.01f)
        assertEquals(433.5f, BatteryVoltage.volts64(99f), 0.01f)
    }

    @Test fun threeSpacedReadingsDecide() {
        val d = BatteryVoltage.Detector()
        assertNull(d.reading(Verdict.NMC_64, 0))
        assertNull(d.reading(Verdict.NMC_64, 5_000)) // too close: not counted
        assertNull(d.reading(Verdict.NMC_64, 20_000))
        assertEquals(64, d.reading(Verdict.NMC_64, 40_000))
        assertTrue(d.nmcSeen)
    }

    @Test fun aDisagreeingReadingStartsAgain() {
        val d = BatteryVoltage.Detector()
        d.reading(Verdict.NMC_64, 0)
        d.reading(Verdict.NMC_64, 20_000)
        assertNull(d.reading(Verdict.NMC_77, 40_000))
        assertNull(d.reading(Verdict.NMC_77, 60_000))
        assertEquals(77, d.reading(Verdict.NMC_77, 80_000))
    }

    @Test fun anNmcReadingCountsAgainstThe51Only() {
        val d = BatteryVoltage.Detector()
        d.reading(Verdict.LFP_51, 0)
        d.reading(Verdict.LFP_51, 20_000)
        d.reading(Verdict.NMC, 30_000)
        assertNull(d.reading(Verdict.LFP_51, 40_000))
        val e = BatteryVoltage.Detector()
        e.reading(Verdict.NMC_64, 0)
        e.reading(Verdict.NMC, 10_000)
        e.reading(Verdict.NMC_64, 20_000)
        assertEquals(64, e.reading(Verdict.NMC_64, 40_000))
    }

    @Test fun nmcIsSeenWithoutItsSize() {
        val d = BatteryVoltage.Detector()
        d.reading(Verdict.NMC, 0)
        d.reading(Verdict.NMC, 20_000)
        assertFalse(d.nmcSeen)
        assertNull(d.reading(Verdict.NMC, 40_000))
        assertTrue(d.nmcSeen)
    }
}
