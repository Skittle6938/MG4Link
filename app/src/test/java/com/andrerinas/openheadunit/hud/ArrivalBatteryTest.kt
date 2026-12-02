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

    /** Bottom right of the picture's area (3 design pixels from the right, 2 from the bottom), GL coordinates. */
    @Test fun `the label sits in the bottom right corner of the picture`() {
        // A 260 px picture drawn 1:1 at (0, 0), label 46 x 62 at the design size.
        assertArrayEquals(intArrayOf(260 - 3 - 46, 2, 46, 62),
            ArrivalBattery.placement(0, 0, 260, 46, 62, labelScale = 1f, pictureScale = 1f))
        // The same picture fitted twice as large into a wider surface at (100, 0).
        assertArrayEquals(intArrayOf(100 + 520 - 6 - 92, 4, 92, 124),
            ArrivalBattery.placement(100, 0, 520, 46, 62, labelScale = 1f, pictureScale = 2f))
    }

    @Test fun `the fill is green from 30 %, amber from 15 %, red below`() {
        assertEquals(ArrivalBattery.GREEN, ArrivalBattery.levelColor(100))
        assertEquals(ArrivalBattery.GREEN, ArrivalBattery.levelColor(30))
        assertEquals(ArrivalBattery.AMBER, ArrivalBattery.levelColor(29))
        assertEquals(ArrivalBattery.AMBER, ArrivalBattery.levelColor(15))
        assertEquals(ArrivalBattery.RED, ArrivalBattery.levelColor(14))
        assertEquals(ArrivalBattery.RED, ArrivalBattery.levelColor(0))
    }

    @Test fun `the drop keeps one size whatever the figure, narrow enough for the cluster's corner`() {
        val drops = listOf("9", "42", "100").map { ArrivalBattery.bitmap(it, 1f, 50) }
        assertEquals(1, drops.map { it.width to it.height }.toSet().size)
        // Right of Maps' centred arrival bar on the 260 px cluster map.
        assertTrue("${drops[0].width} px", drops[0].width <= 46)
        assertTrue("taller than wide", drops[0].height > drops[0].width)
        assertTrue(ArrivalBattery.bitmap("42", 2f, 42).width > drops[0].width * 1.8)
    }

    /** From the tip up in the level's colour, the dark body above; nothing round the drop. */
    @Test fun `the drop fills up from its tip, in its level's colour`() {
        val scale = 2f
        val drop = ArrivalBattery.bitmap("49", scale, 49)
        val cx = drop.width / 2
        val tip = drop.height - ArrivalBattery.ROOM * scale
        val head = tip - ArrivalBattery.HEAD * scale * 13f / 7f // the head's centre
        // The bitmap's corner is outside the round head: see-through.
        assertEquals(0, drop.getPixel(0, 0) ushr 24)
        // Half full: the level near the tip, the dark body at the top of the head.
        assertClose(ArrivalBattery.GREEN, drop.getPixel(cx, (tip - 4 * scale).toInt()))
        val body = drop.getPixel(cx, (head - 12 * scale).toInt())
        assertTrue(Integer.toHexString(body), (body ushr 24) >= 0xD0 && (body shr 16 and 0xFF) < 0x40)
        // Full: the level up to the top of the head. Nearly empty: still a red drop at the tip.
        assertClose(ArrivalBattery.GREEN, ArrivalBattery.bitmap("100", scale, 100).getPixel(cx, (head - 12 * scale).toInt()))
        assertClose(ArrivalBattery.RED, ArrivalBattery.bitmap("9", scale, 9).getPixel(cx, (tip - 2.5f * scale).toInt()))
    }

    /** The widest figures and the bolt stay inside the drop (white is only the figure and the bolt). */
    @Test fun `the figure and the bolt stay inside the drop`() {
        val scale = 2f
        for (text in listOf("88", "100", "9")) {
            val drop = ArrivalBattery.bitmap(text, scale, 50)
            val cx = drop.width - (ArrivalBattery.ROOM + ArrivalBattery.HEAD) * scale
            val cy = drop.height - ArrivalBattery.ROOM * scale - ArrivalBattery.HEAD * scale * 13f / 7f
            val radius = ArrivalBattery.HEAD * scale
            val below = radius * 13f / 7f
            val outline = 0.7f * scale // half the outline's width
            // The drop's half-width at each height under the head's centre, from its side curve.
            val side = (0..2000).map { i ->
                val t = i / 2000f
                val u = 1 - t
                (3 * u * u * t * 0.75f * radius + 3 * u * t * t * below + t * t * t * below) to
                    (radius * u * u * u + 3 * radius * u * u * t)
            }
            var white = 0
            for (y in 0 until drop.height) for (x in 0 until drop.width) {
                val pixel = drop.getPixel(x, y)
                if ((pixel shr 16 and 0xFF) < 0xF8 || (pixel shr 8 and 0xFF) < 0xF8 || (pixel and 0xFF) < 0xF8) continue
                white++
                val dx = kotlin.math.abs(x + 0.5f - cx)
                val dy = y + 0.5f - cy
                val half = if (dy <= 0) kotlin.math.sqrt(maxOf(0f, radius * radius - dy * dy))
                    else side.minByOrNull { kotlin.math.abs(it.first - dy) }!!.second
                assertTrue("$text at $x,$y: ${"%.1f".format(dx)} of ${"%.1f".format(half)} px", dx < half - outline)
            }
            assertTrue("$text drawn", white > 50)
        }
    }

    /** The white under the figure, which ends a few pixels below the head's centre, is the bolt. */
    @Test fun `a bolt is drawn under the figure`() {
        val scale = 2f
        for (text in listOf("49", "100", "9")) {
            val drop = ArrivalBattery.bitmap(text, scale, 49)
            val cy = drop.height - ArrivalBattery.ROOM * scale - ArrivalBattery.HEAD * scale * 13f / 7f
            var white = 0
            for (y in (cy + 6 * scale).toInt() until drop.height) for (x in 0 until drop.width) {
                val pixel = drop.getPixel(x, y)
                if ((pixel shr 16 and 0xFF) >= 0xF8 && (pixel shr 8 and 0xFF) >= 0xF8 && (pixel and 0xFF) >= 0xF8) white++
            }
            assertTrue("$text: $white white pixels under the figure", white > 40)
        }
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
