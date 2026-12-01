package com.andrerinas.openheadunit.hud

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode

/** #86: MG4Link's estimate of the battery at the next stop, over the extra map. */
@ConscryptMode(ConscryptMode.Mode.OFF)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [28])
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

    @Test fun `the label grows with the density the map is declared at`() {
        assertEquals(1f, ArrivalBattery.scale(104), 0.001f)
        assertEquals(160 / 104f, ArrivalBattery.scale(160), 0.001f)
    }

    /** Bottom right of the picture's area, 6 design pixels in, in GL coordinates (bottom-up). */
    @Test fun `the label sits in the bottom right corner of the picture`() {
        // A 260 px picture drawn 1:1 at (0, 0), label 60 x 24 at the design size.
        assertArrayEquals(intArrayOf(260 - 6 - 60, 6, 60, 24),
            ArrivalBattery.placement(0, 0, 260, 60, 24, labelScale = 1f, pictureScale = 1f))
        // The same picture fitted twice as large into a wider surface at (100, 0).
        assertArrayEquals(intArrayOf(100 + 520 - 12 - 120, 12, 120, 48),
            ArrivalBattery.placement(100, 0, 520, 60, 24, labelScale = 1f, pictureScale = 2f))
    }

    @Test fun `the label is a small battery with no background, wide enough for its text`() {
        val small = ArrivalBattery.bitmap("≈ 42 %", 1f)
        val large = ArrivalBattery.bitmap("≈ 42 %", 2f)
        assertTrue(small.width > small.height * 2)
        assertTrue(large.width > small.width * 1.8)
        // No background: the corner and the space between outline and figure stay see-through.
        assertEquals(0, small.getPixel(0, 0) ushr 24)
        assertTrue((small.getPixel(small.width / 2, small.height / 2 - small.height / 3) ushr 24) < 0xFF)
        // The outline's left side is drawn, opaque, half-way down.
        val outline = (0 until small.width / 4).maxOf { small.getPixel(it, small.height / 2) ushr 24 }
        assertEquals(0xFF, outline)
    }
}
