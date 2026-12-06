package com.andrerinas.openheadunit.vehicle

import android.app.Application
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.math.roundToInt

/**
 * MG4Link's own measurement of the battery's usable capacity while driving, as MG4 Dash measures
 * it: energy out of the pack divided by the charge it lost, kept per 15 % of charge.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [33])
class BatteryCapacityMeterTest {

    private val context: Context = RuntimeEnvironment.getApplication()
    private val day = 24 * 3600_000L

    /** Elapsed time of the next reading, one per second as the car gives them. */
    private var clock = 10_000_000L

    @Before
    fun setUp() {
        Mg4DashBattery.forgetLastReading()
        BatteryCapacityMeter.clear(context)
        // A reading long after the previous test's: a gap, which starts the measurement afresh.
        clock += 3_600_000L
        BatteryCapacityMeter.reading(context, null, null, null, plugged = false, nowMs = clock)
    }

    /** The meter and MG4 Dash's last reading live as long as the test JVM: nothing left for the next class. */
    @After
    fun tearDown() {
        BatteryCapacityMeter.clear(context)
        Mg4DashBattery.forgetLastReading()
    }

    /**
     * Drives at [powerW] from [fromPercent] until [toPercent], on a pack of [usableKwh]: the
     * charge falls by exactly the energy used. Returns the charge reached.
     */
    private fun drive(fromPercent: Double, toPercent: Double, usableKwh: Double = 61.0, powerW: Float = 20_000f): Double {
        var soc = fromPercent
        val step = powerW / 1000.0 / 3600.0 / usableKwh * 100.0
        reading(soc, powerW)
        while (soc - step >= toPercent) {
            soc -= step
            reading(soc, powerW)
        }
        return soc
    }

    private fun reading(soc: Double, powerW: Float?, plugged: Boolean = false, stepMs: Long = 1_000L) {
        clock += stepMs
        BatteryCapacityMeter.reading(context, powerW, soc.roundToInt(), soc.toFloat(), plugged, clock)
    }

    private fun storeSamples(json: String) {
        context.getSharedPreferences("battery_capacity_meter", Context.MODE_PRIVATE).edit()
            .putString("samples", json).commit()
    }

    @Test
    fun `15 % of charge used while driving gives one sample of the pack's usable capacity`() {
        drive(80.0, 66.0)
        assertTrue(BatteryCapacityMeter.samples(context).isEmpty())
        drive(66.0, 64.0)
        val sample = BatteryCapacityMeter.samples(context).single()
        assertEquals(61f, sample.kwh, 0.3f)
        assertTrue(sample.drop >= BatteryCapacityMeter.MIN_DROP)
        assertEquals(61f, BatteryCapacityMeter.capacityKwh(context)!!, 0.3f)
        // The next sample starts from the sample's end: about 1 % so far.
        assertEquals(1f, BatteryCapacityMeter.progressPercent(context), 0.5f)
    }

    @Test
    fun `charging in the middle of the measurement is left out`() {
        drive(80.0, 72.0)
        // Plugged in: the charge rises, the pack takes energy in; none of it is counted.
        var soc = 72.0
        repeat(600) {
            soc += 0.02
            reading(soc, -11_000f, plugged = true)
        }
        drive(soc, soc - 8.0)
        assertEquals(61f, BatteryCapacityMeter.samples(context).single().kwh, 0.3f)
    }

    @Test
    fun `a gap in the readings is not counted`() {
        val reached = drive(80.0, 74.0)
        // 20 s without readings while the charge fell by 1 %: neither the energy nor the drop count.
        reading(reached - 1.0, 20_000f, stepMs = 20_000L)
        drive(reached - 1.0, reached - 11.0)
        assertEquals(61f, BatteryCapacityMeter.samples(context).single().kwh, 0.3f)
    }

    @Test
    fun `a jump of the charge reading is not counted as charge used`() {
        val reached = drive(80.0, 74.0)
        // The car corrects its charge by 3 % at once: no energy went with it.
        drive(reached - 3.0, reached - 13.0)
        assertEquals(61f, BatteryCapacityMeter.samples(context).single().kwh, 0.3f)
    }

    @Test
    fun `no power reading, no measurement`() {
        var soc = 80.0
        repeat(3_000) {
            soc -= 0.01
            reading(soc, null)
        }
        assertTrue(BatteryCapacityMeter.samples(context).isEmpty())
        assertEquals(0f, BatteryCapacityMeter.progressPercent(context), 0.01f)
    }

    @Test
    fun `the capacity is the median of the last 30 days, else of all samples`() {
        val now = System.currentTimeMillis()
        storeSamples("""[{"t":${now - 40 * day},"k":50.0,"d":15.0},{"t":${now - 5 * day},"k":60.0,"d":15.0}]""")
        assertEquals(60f, BatteryCapacityMeter.capacityKwh(context)!!, 0.01f)
        storeSamples("""[{"t":${now - 40 * day},"k":50.0,"d":15.0},{"t":${now - 35 * day},"k":52.0,"d":30.0}]""")
        assertEquals(52f, BatteryCapacityMeter.capacityKwh(context)!!, 0.01f)
        storeSamples("[]")
        assertNull(BatteryCapacityMeter.capacityKwh(context))
    }

    @Test
    fun `the drop built up so far is saved for MG4Link's next start`() {
        drive(80.0, 72.0)
        // Saved every 30 s: what a restart reads back.
        val saved = context.getSharedPreferences("battery_capacity_meter", Context.MODE_PRIVATE).getFloat("acc_drop", 0f)
        assertTrue("saved $saved", saved in 7.0f..8.0f)
        assertEquals(8f, BatteryCapacityMeter.progressPercent(context), 0.5f)
    }

    @Test
    fun `clearing forgets the samples and the drop built up`() {
        drive(80.0, 60.0)
        drive(60.0, 55.0)
        BatteryCapacityMeter.clear(context)
        assertTrue(BatteryCapacityMeter.samples(context).isEmpty())
        assertEquals(0f, BatteryCapacityMeter.progressPercent(context), 0.01f)
    }

    @Test
    fun `MG4 Dash's reset is followed once, and an older copy never undoes it`() {
        val now = System.currentTimeMillis()
        val own = """[{"t":${now - day},"k":55.0,"d":20.0}]"""
        storeSamples(own)
        // First reading of MG4 Dash's samples: nothing to follow yet.
        BatteryCapacityMeter.followDashReset(context, listOf(now - 3 * day, now - 2 * day))
        assertEquals(1, BatteryCapacityMeter.samples(context).size)
        // An older copy (a backup restored, or read late) does not count as a reset...
        BatteryCapacityMeter.followDashReset(context, listOf(now - 3 * day))
        assertEquals(1, BatteryCapacityMeter.samples(context).size)
        // ...nor moves the newest seen back: a list whose oldest sample was dropped is no reset either.
        BatteryCapacityMeter.followDashReset(context, listOf(now - 2 * day, now))
        assertEquals(1, BatteryCapacityMeter.samples(context).size)
        // MG4 Dash's list emptied: MG4Link forgets its own measurement.
        BatteryCapacityMeter.followDashReset(context, emptyList())
        assertTrue(BatteryCapacityMeter.samples(context).isEmpty())
        // MG4Link measures again, MG4 Dash's first new sample comes: no second clear.
        storeSamples(own)
        BatteryCapacityMeter.followDashReset(context, listOf(now + 1))
        assertEquals(1, BatteryCapacityMeter.samples(context).size)
    }
}
