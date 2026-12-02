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

    /** Bottom right of the picture's area (3 design pixels from the right, 6 from the bottom), GL coordinates. */
    @Test fun `the label sits in the bottom right corner of the picture`() {
        // A 260 px picture drawn 1:1 at (0, 0), label 60 x 24 at the design size.
        assertArrayEquals(intArrayOf(260 - 3 - 60, 6, 60, 24),
            ArrivalBattery.placement(0, 0, 260, 60, 24, labelScale = 1f, pictureScale = 1f))
        // The same picture fitted twice as large into a wider surface at (100, 0).
        assertArrayEquals(intArrayOf(100 + 520 - 6 - 120, 12, 120, 48),
            ArrivalBattery.placement(100, 0, 520, 60, 24, labelScale = 1f, pictureScale = 2f))
    }

    @Test fun `the fill is green from 30 %, amber from 15 %, red below`() {
        assertEquals(ArrivalBattery.GREEN, ArrivalBattery.levelColor(100))
        assertEquals(ArrivalBattery.GREEN, ArrivalBattery.levelColor(30))
        assertEquals(ArrivalBattery.AMBER, ArrivalBattery.levelColor(29))
        assertEquals(ArrivalBattery.AMBER, ArrivalBattery.levelColor(15))
        assertEquals(ArrivalBattery.RED, ArrivalBattery.levelColor(14))
        assertEquals(ArrivalBattery.RED, ArrivalBattery.levelColor(0))
    }

    @Test fun `the battery keeps one width whatever the figure, narrow enough for the cluster's corner`() {
        val widths = listOf("9", "42", "100").map { ArrivalBattery.bitmap(it, 1f, 50).width }
        assertEquals(1, widths.toSet().size)
        // Right of Maps' centred arrival bar on the 260 px cluster map.
        assertTrue("${widths[0]} px", widths[0] <= 46)
        assertTrue(ArrivalBattery.bitmap("42", 2f, 42).width > widths[0] * 1.8)
    }

    /** No outline: charged from the left in the level's colour, the rest the empty grey. */
    @Test fun `the battery empties from the right, in its level's colour`() {
        val scale = 2f
        val room = 3 * scale
        val battery = ArrivalBattery.bitmap("42", scale, 42)
        // Nothing around the battery: its corner stays see-through.
        assertEquals(0, battery.getPixel(0, 0) ushr 24)
        // Half-way down the body, which sits under the caption at the bottom of the bitmap.
        val y = (battery.height - room - 10 * scale).toInt()
        assertClose(ArrivalBattery.GREEN, battery.getPixel((room + 2 * scale).toInt(), y))
        val emptyPixel = battery.getPixel((room + 31 * scale).toInt(), y)
        assertTrue((emptyPixel ushr 24) in 0x80..0xD0)
        val red = ArrivalBattery.bitmap("9", scale, 9)
        assertClose(ArrivalBattery.RED, red.getPixel((room + 1.5f * scale).toInt(), y))
    }

    /** Same colour give or take the text's soft shadow and anti-aliasing. */
    private fun assertClose(expected: Int, actual: Int) {
        for (shift in listOf(16, 8, 0)) {
            val e = expected shr shift and 0xFF
            val a = actual shr shift and 0xFF
            assertTrue("expected ${Integer.toHexString(expected)}, was ${Integer.toHexString(actual)}", kotlin.math.abs(e - a) <= 12)
        }
    }
}
