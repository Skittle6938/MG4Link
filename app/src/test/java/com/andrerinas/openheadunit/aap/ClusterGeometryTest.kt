package com.andrerinas.openheadunit.aap

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #77: the cluster display declared so that the phone draws exactly the tile's pixels, where that
 * picture is in the codec frame, how it is copied to the tile, and the refusal guard.
 *
 * The places are those measured on a phone on 2026-11-29, in Android Auto's own display parameters
 * ("bounds: Rect(346, 12 - 933, 708)" for a 587x696 tile) and in grabbed frames.
 */
class ClusterGeometryTest {

    /** Every tile size of MG4 Dash, with the widths seen on the car (587 for 595), and the cluster's square. */
    private val tiles = listOf(
        595 to 411, 595 to 274, 595 to 696, 1202 to 696, 1202 to 411, 879 to 336, 879 to 688, 1773 to 336,
        587 to 411, 587 to 274, 587 to 696, 659 to 252, 1189 to 410, 260 to 260,
    )

    @Test fun `every tile of MG4 Dash is drawn at its exact size`() {
        for ((w, h) in tiles) {
            val layout = ClusterGeometry.forTile(w, h)
            assertEquals("$w x $h", w, layout.contentWidth)
            assertEquals("$w x $h", h, layout.contentHeight)
            assertTrue("$w x $h", layout.marginWidth >= 0 && layout.marginHeight >= 0)
            assertEquals("$w x $h", layout.codecWidth, layout.left + layout.contentWidth + layout.right)
            assertEquals("$w x $h", layout.codecHeight, layout.top + layout.contentHeight + layout.bottom)
        }
    }

    @Test fun `the smallest landscape frame that holds the tile`() {
        assertEquals(ClusterGeometry.RES_800x480, ClusterGeometry.forTile(595, 411).resolution)
        assertEquals(ClusterGeometry.RES_800x480, ClusterGeometry.forTile(800, 480).resolution)
        assertEquals(0, ClusterGeometry.forTile(800, 480).marginWidth)
        assertEquals(ClusterGeometry.RES_1280x720, ClusterGeometry.forTile(801, 480).resolution)
        assertEquals(ClusterGeometry.RES_1280x720, ClusterGeometry.forTile(595, 696).resolution)
        assertEquals(ClusterGeometry.RES_1280x720, ClusterGeometry.forTile(1202, 411).resolution)
        assertEquals(ClusterGeometry.RES_1920x1080, ClusterGeometry.forTile(1773, 336).resolution)
        assertEquals(ClusterGeometry.RES_1920x1080, ClusterGeometry.forTile(1280, 721).resolution)
    }

    @Test fun `never a portrait frame, the phone drops the connection for one`() {
        for ((w, h) in tiles + listOf(300 to 700, 400 to 1000, 587 to 696)) {
            val layout = ClusterGeometry.forTile(w, h)
            assertTrue("$w x $h", layout.codecWidth > layout.codecHeight)
        }
    }

    @Test fun `the picture is where the phone was measured to draw it`() {
        // tile -> left, top of the picture in the codec frame
        val measured = mapOf(
            (587 to 696) to (346 to 12),
            (595 to 411) to (102 to 34),
            (595 to 274) to (102 to 103),
            (595 to 696) to (342 to 12),
            (1202 to 696) to (39 to 12),
            (1202 to 411) to (39 to 154),
            (879 to 688) to (200 to 16),
            (1773 to 336) to (73 to 372),
            (587 to 411) to (106 to 34),
            (1189 to 410) to (45 to 155),
            (260 to 260) to (270 to 110),
        )
        for ((tile, place) in measured) {
            val layout = ClusterGeometry.forTile(tile.first, tile.second)
            assertEquals("$tile", place, layout.left to layout.top)
        }
        // Android Auto's own "bounds: Rect(346, 12 - 933, 708)" in 1280x720.
        val layout = ClusterGeometry.forTile(587, 696)
        assertEquals(1280 to 720, layout.codecWidth to layout.codecHeight)
        assertEquals(933, layout.left + layout.contentWidth)
        assertEquals(708, layout.top + layout.contentHeight)
    }

    @Test fun `an odd margin gives its extra pixel to the right or the bottom`() {
        val wide = ClusterGeometry.forTile(587, 696)
        assertEquals(693, wide.marginWidth)
        assertEquals(346 to 347, wide.left to wide.right)
        val tall = ClusterGeometry.forTile(595, 411)
        assertEquals(69, tall.marginHeight)
        assertEquals(34 to 35, tall.top to tall.bottom)
    }

    @Test fun `a tile larger than the largest frame keeps its shape, as large as fits`() {
        val wide = ClusterGeometry.forTile(3840, 1080)
        assertEquals(ClusterGeometry.RES_1920x1080, wide.resolution)
        assertEquals(1920 to 540, wide.contentWidth to wide.contentHeight)
        val square = ClusterGeometry.forTile(2000, 2000)
        assertEquals(1080 to 1080, square.contentWidth to square.contentHeight)
        val tall = ClusterGeometry.forTile(1000, 3000)
        assertEquals(360 to 1080, tall.contentWidth to tall.contentHeight)
    }

    @Test fun `no tile size, the default 1280 x 720 without margins`() {
        assertEquals(ClusterGeometry.DEFAULT, ClusterGeometry.forTile(0, 0))
        assertEquals(ClusterGeometry.DEFAULT, ClusterGeometry.forTile(-5, 300))
        assertEquals(1280 to 720, ClusterGeometry.DEFAULT.contentWidth to ClusterGeometry.DEFAULT.contentHeight)
    }

    @Test fun `a surface of the picture's size gets it pixel for pixel`() {
        for ((w, h) in tiles) {
            val target = ClusterCrop.viewport(w, h, w, h)
            assertEquals("$w x $h", ClusterCrop.Viewport(0, 0, w, h, scaled = false), target)
        }
    }

    @Test fun `a surface of another size gets the whole picture, one scale for both axes, centred`() {
        val cases = listOf(
            // surface, picture
            (879 to 688) to (587 to 696),
            (587 to 696) to (879 to 688),
            (595 to 274) to (595 to 411),
            (260 to 260) to (480 to 480),
            (1773 to 336) to (1202 to 411),
            (588 to 696) to (587 to 696),
        )
        for ((surface, picture) in cases) {
            val (sw, sh) = surface
            val (pw, ph) = picture
            val target = ClusterCrop.viewport(sw, sh, pw, ph)
            val label = "$picture in $surface"
            assertTrue(label, target.scaled)
            // Whole: inside the surface, touching it on one axis at least.
            assertTrue(label, target.width <= sw && target.height <= sh)
            assertTrue(label, target.width == sw || target.height == sh)
            // Undistorted: the picture's shape, to the rounding of one pixel.
            assertTrue(label, Math.abs(target.width.toLong() * ph - target.height.toLong() * pw) <= maxOf(pw, ph))
            // Centred, on the bottom-left origin GL uses.
            assertEquals(label, (sw - target.width) / 2, target.left)
            assertEquals(label, (sh - target.height) / 2, target.bottom)
        }
    }

    @Test fun `the fit never stretches a picture to a surface of another shape`() {
        val target = ClusterCrop.viewport(1000, 200, 500, 500)
        assertEquals(200 to 200, target.width to target.height)
        assertEquals(400 to 0, target.left to target.bottom)
        assertFalse(ClusterCrop.viewport(500, 500, 500, 500).scaled)
    }

    @Test fun `the crop's texture coordinates, bottom-left origin`() {
        val uv = ClusterCrop.texCoords(800, 480, 270, 110, 260, 260)
        assertArrayEquals(floatArrayOf(0.3375f, 0.229166f, 0.6625f, 0.229166f, 0.3375f, 0.770833f, 0.6625f, 0.770833f), uv, 0.0001f)
        // The 587x696 picture of a 1280x720 frame: columns 346 to 932, rows 12 to 707.
        val tile = ClusterCrop.texCoords(1280, 720, 346, 12, 587, 696)
        assertEquals(346f / 1280f, tile[0], 0.00001f)
        assertEquals(933f / 1280f, tile[2], 0.00001f)
        assertEquals(1f - 708f / 720f, tile[1], 0.00001f)
        assertEquals(1f - 12f / 720f, tile[5], 0.00001f)
    }

    @Test fun `two quick sessions that never open the cluster stop declaring it, any opening resets`() {
        val never = "declared, never opened"
        assertEquals(1, ClusterRefusals.next(0, never, 900))
        assertEquals(2, ClusterRefusals.next(1, never, 1_200))
        assertEquals(1, ClusterRefusals.next(1, never, 60_000))
        assertEquals(0, ClusterRefusals.next(1, "streamed", 1_000))
    }

    @Test fun `refusals stop the cluster display on the cluster only, never for another app's tile`() {
        val cluster = com.andrerinas.openheadunit.utils.Settings.MAP_TARGET_CLUSTER
        val dash = com.andrerinas.openheadunit.utils.Settings.MAP_TARGET_DASH
        assertEquals(false, ClusterRefusals.stopsDeclaring(1, cluster))
        assertEquals(true, ClusterRefusals.stopsDeclaring(2, cluster))
        assertEquals(false, ClusterRefusals.stopsDeclaring(2, dash))
        assertEquals(false, ClusterRefusals.stopsDeclaring(5, dash))
    }
}
