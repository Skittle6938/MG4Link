package com.andrerinas.openheadunit.vehicle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToLong

/** The driver's pace on fast roads against Google's, from the time to arrival Maps gives with its guidance. */
class ConsumptionPaceTest {

    /** Guidance as Maps gives it: Google expects [googleKmh], the time left falls by the pace when driving faster. */
    private class Road(val pace: ConsumptionPace = ConsumptionPace()) {
        var nowMs = 1_000_000L
        var leftS = 7_200.0
        var leftM = 250_000.0
        var changes = 0

        /** Drives [seconds] at [kmh] where Google expects [googleKmh], a reading every [stepS]. */
        fun drive(seconds: Int, kmh: Float, googleKmh: Float = 120f, habit: Double = 1.0, apply: Boolean = true, stepS: Int = 5,
            minutes: Boolean = false) {
            repeat(seconds / stepS) {
                nowMs += stepS * 1000L
                leftS -= stepS * kmh / googleKmh
                leftM -= stepS * kmh / 3.6
                val shown = if (minutes) (leftS / 60).roundToLong() * 60 else leftS.roundToLong()
                if (pace.tick(nowMs, kmh, shown, leftM.toInt(), habit, apply)) changes++
            }
        }
    }

    @Test fun `130 where Google expects 120, the air sent goes up by the pace squared, once`() {
        val road = Road()
        road.drive(590, 130f)
        assertNull(road.pace.pace())
        assertEquals(1.0, road.pace.correction, 0.0)
        road.drive(20, 130f)
        assertEquals(130.0 / 120, road.pace.pace()!!, 0.01)
        assertEquals((130.0 / 120) * (130.0 / 120), road.pace.correction, 0.01)
        // Then it holds: no new model for Maps every few seconds.
        road.drive(1_800, 130f)
        assertEquals(1, road.changes)
    }

    @Test fun `the usual pace is no correction, nor a small difference`() {
        val usual = Road()
        usual.drive(1_200, 130f, habit = (130.0 / 120) * (130.0 / 120))
        assertEquals(1.0, usual.pace.correction, 0.0)
        val close = Road()
        close.drive(1_200, 121f)
        assertEquals(1.0, close.pace.correction, 0.0)
        assertEquals(0, close.changes)
    }

    @Test fun `observing, nothing is corrected, but the pace is measured for the habit`() {
        val road = Road()
        road.drive(1_200, 130f, apply = false)
        assertEquals(1.0, road.pace.correction, 0.0)
        val (pace2S, s) = road.pace.drain()
        assertTrue(s >= 550)
        assertEquals((130.0 / 120) * (130.0 / 120), pace2S / s, 0.02)
        // Drained: zero until more is measured.
        assertEquals(0.0, road.pace.drain().second, 0.0)
    }

    @Test fun `a time left in whole minutes is too coarse to say`() {
        val road = Road()
        road.drive(1_200, 130f, minutes = true)
        assertNull(road.pace.pace())
        assertEquals(1.0, road.pace.correction, 0.0)
    }

    @Test fun `slow traffic, a jam announced or a gap start the window again`() {
        val slow = Road()
        slow.drive(590, 130f)
        slow.drive(70, 40f)
        slow.drive(30, 130f)
        assertNull(slow.pace.pace())
        // A short slowdown, under a minute, does not.
        val brief = Road()
        brief.drive(400, 130f)
        brief.drive(30, 50f)
        brief.drive(220, 130f)
        assertTrue(brief.pace.pace() != null)
        // Maps announces a jam: the time left jumps by 10 minutes.
        val jam = Road()
        jam.drive(590, 130f)
        jam.leftS += 600
        jam.drive(30, 130f)
        assertNull(jam.pace.pace())
        // No reading for 30 s.
        val gap = Road()
        gap.drive(590, 130f)
        gap.nowMs += 30_000
        gap.leftS -= 30 * 130.0 / 120
        gap.leftM -= 30 * 130 / 3.6
        gap.drive(30, 130f)
        assertNull(gap.pace.pace())
    }

    @Test fun `guidance ending takes the correction off at once`() {
        val road = Road()
        road.drive(700, 130f)
        assertTrue(road.pace.correction > 1.1)
        assertTrue(road.pace.tick(road.nowMs + 5_000, 130f, null, null, 1.0, true))
        assertEquals(1.0, road.pace.correction, 0.0)
        assertFalse(road.pace.tick(road.nowMs + 10_000, 130f, null, null, 1.0, true))
    }

    @Test fun `a short gap in the guidance keeps the correction, a long one takes it off`() {
        val road = Road()
        road.drive(700, 130f)
        val held = road.pace.correction
        assertTrue(held > 1.1)
        // 90 s without figures, the guidance still on: held, nothing new for Maps.
        var t = road.nowMs
        repeat(18) {
            t += 5_000
            assertFalse(road.pace.tick(t, 130f, null, null, 1.0, true, gap = true))
        }
        assertEquals(held, road.pace.correction, 0.0)
        // Figures again: the window starts again, the correction holds until it is full.
        road.nowMs = t
        road.leftS -= 90 * 130.0 / 120
        road.leftM -= 90 * 130 / 3.6
        road.drive(300, 130f)
        assertEquals(held, road.pace.correction, 0.0)
        assertNull(road.pace.pace())
        assertEquals(1, road.changes)
        // Then more than 2 minutes without figures: off.
        t = road.nowMs
        var off = false
        repeat(30) {
            t += 5_000
            off = road.pace.tick(t, 130f, null, null, 1.0, true, gap = true) || off
        }
        assertTrue(off)
        assertEquals(1.0, road.pace.correction, 0.0)
    }

    @Test fun `the correction changes at most every 5 minutes and stays within 0,7 to 1,4`() {
        val road = Road()
        road.drive(700, 130f)
        val first = road.pace.correction
        road.drive(120, 150f)
        assertEquals(first, road.pace.correction, 0.0)
        road.drive(900, 170f)
        assertEquals(ConsumptionPace.MAX_CORRECTION, road.pace.correction, 0.0)
        val slower = Road()
        slower.drive(900, 105f)
        assertEquals((105.0 / 120) * (105.0 / 120), slower.pace.correction, 0.01)
        val slowest = Road()
        slowest.drive(900, 95f)
        assertEquals(ConsumptionPace.MIN_CORRECTION, slowest.pace.correction, 0.0)
    }

    @Test fun `the habit starts at the first trip, then moves a little with each`() {
        assertEquals(0.0, ConsumptionPace.habit(0.0, 0, 1.2 * 200, 200.0), 0.0)
        assertEquals(1.2, ConsumptionPace.habit(0.0, 0, 1.2 * 600, 600.0), 1e-9)
        // Second trip: half way, for a full half hour of fast road.
        assertEquals(1.1, ConsumptionPace.habit(1.2, 1, 1.0 * 1_800, 1_800.0), 1e-9)
        // Much later: 3 % per trip, less for a short one.
        assertEquals(1.2 - 0.03 * 0.2, ConsumptionPace.habit(1.2, 100, 1.0 * 1_800, 1_800.0), 1e-9)
        assertEquals(1.2 - 0.03 * 0.2 * 0.5, ConsumptionPace.habit(1.2, 100, 1.0 * 900, 900.0), 1e-9)
        // Never an absurd pace.
        assertEquals(ConsumptionPace.MAX_CORRECTION * ConsumptionPace.MAX_CORRECTION, ConsumptionPace.habit(0.0, 0, 9.0 * 600, 600.0), 1e-9)
        // And as slow as the pace may be, squared.
        assertEquals(ConsumptionPace.MIN_CORRECTION * ConsumptionPace.MIN_CORRECTION, ConsumptionPace.habit(0.0, 0, 0.1 * 600, 600.0), 1e-9)
        assertEquals(1.2, ConsumptionPace.habit(1.2, 3, Double.NaN, 600.0), 0.0)
    }
}
