package com.andrerinas.openheadunit.hud

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** #86: MG4Link's estimate of the battery at the next stop, over the cluster map. */
class ArrivalBatteryTest {

    @After fun reset() = ArrivalBattery.onRemaining(null, nowMs = 0)

    @Test fun `the remaining distance uses its share of the car's range`() {
        // 80 % and 300 km of range: 60 km to go uses a fifth of it.
        assertEquals(64, ArrivalBattery.estimate(80.0, 300, 60_000))
        assertEquals(80, ArrivalBattery.estimate(80.0, 300, 0))
    }

    @Test fun `never below zero, and rounded`() {
        assertEquals(0, ArrivalBattery.estimate(20.0, 100, 150_000))
        assertEquals(43, ArrivalBattery.estimate(50.0, 200, 27_000)) // 43.25
    }

    @Test fun `no figure without the car's range`() {
        assertNull(ArrivalBattery.estimate(80.0, 0, 10_000))
        assertNull(ArrivalBattery.estimate(Double.NaN, 300, 10_000))
    }

    @Test fun `a remaining distance is kept for 30 s, then forgotten`() {
        ArrivalBattery.onRemaining(12_000, nowMs = 1_000)
        assertEquals(12_000, ArrivalBattery.remaining(nowMs = 31_000))
        assertNull(ArrivalBattery.remaining(nowMs = 31_001))
    }

    @Test fun `guidance ending clears it`() {
        ArrivalBattery.onRemaining(12_000, nowMs = 1_000)
        ArrivalBattery.onRemaining(null, nowMs = 2_000)
        assertNull(ArrivalBattery.remaining(nowMs = 2_000))
    }

    @Test fun `the label sits at the map's bottom right, above Maps' arrival bar`() {
        // A 260 px map at (1300, 130) on a 1920 x 720 cluster.
        assertArrayEquals(intArrayOf(1920 - 1560 + 6, 720 - 390 + 38),
            ArrivalBattery.offsets(1920, 720, 1300, 130, 260))
    }
}
