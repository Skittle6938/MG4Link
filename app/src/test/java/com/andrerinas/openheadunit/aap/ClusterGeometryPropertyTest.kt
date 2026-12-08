package com.andrerinas.openheadunit.aap

import com.andrerinas.openheadunit.testing.Property.forAll
import com.andrerinas.openheadunit.testing.intIn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * #77 and #82 as properties. The cluster map took seven tries in one day: a portrait codec frame
 * dropped the connection, even margins drew an odd tile one pixel off, a scaled shape blurred it.
 * What held in the end, for every tile size: the phone draws exactly the tile's pixels.
 */
class ClusterGeometryPropertyTest {

    private val frames = listOf(
        Triple(ClusterGeometry.RES_800x480, 800, 480),
        Triple(ClusterGeometry.RES_1280x720, 1280, 720),
        Triple(ClusterGeometry.RES_1920x1080, 1920, 1080),
    )

    @Test fun `a tile that fits is drawn at its exact size, in the smallest frame that holds it`() {
        forAll({ it.intIn(1..1920) to it.intIn(1..1080) }, cases = 5_000) { (w, h) ->
            val layout = ClusterGeometry.forTile(w, h)
            assertEquals(w to h, layout.contentWidth to layout.contentHeight)
            val smallest = frames.first { (_, fw, fh) -> w <= fw && h <= fh }
            assertEquals(smallest, Triple(layout.resolution, layout.codecWidth, layout.codecHeight))
        }
    }

    @Test fun `whatever the tile, the frame is a landscape one the phone takes, and margins split with the odd pixel right and below`() {
        forAll({ it.intIn(-10..5_000) to it.intIn(-10..5_000) }, cases = 5_000) { (w, h) ->
            val l = ClusterGeometry.forTile(w, h)
            assertTrue(Triple(l.resolution, l.codecWidth, l.codecHeight) in frames)
            assertTrue(l.marginWidth >= 0 && l.marginHeight >= 0)
            assertTrue(l.contentWidth >= 1 && l.contentHeight >= 1)
            assertEquals(l.marginWidth, l.left + l.right)
            assertEquals(l.marginHeight, l.top + l.bottom)
            assertTrue(l.right - l.left in 0..1)
            assertTrue(l.bottom - l.top in 0..1)
        }
    }

    @Test fun `a tile larger than every frame keeps its shape, as large as fits`() {
        val gen = { r: java.util.Random ->
            if (r.nextBoolean()) r.intIn(1_921..8_000) to r.intIn(1..8_000) else r.intIn(1..8_000) to r.intIn(1_081..8_000)
        }
        forAll(gen, cases = 5_000) { (w, h) ->
            val l = ClusterGeometry.forTile(w, h)
            assertEquals(1920 to 1080, l.codecWidth to l.codecHeight)
            // One side fills the frame, the other is the tile's shape rounded to the pixel (1 at least).
            if (l.contentWidth == 1920) {
                val exact = 1920.0 * h / w
                assertTrue(abs(l.contentHeight - exact) <= 0.5 || l.contentHeight == 1 && exact < 1)
            } else {
                assertEquals(1080, l.contentHeight)
                val exact = 1080.0 * w / h
                assertTrue(abs(l.contentWidth - exact) <= 0.5 || l.contentWidth == 1 && exact < 1)
            }
        }
    }

    @Test fun `an empty tile gets the default frame`() {
        val gen = { r: java.util.Random ->
            if (r.nextBoolean()) r.intIn(-5_000..0) to r.intIn(-5_000..5_000) else r.intIn(-5_000..5_000) to r.intIn(-5_000..0)
        }
        forAll(gen) { (w, h) -> assertEquals(ClusterGeometry.DEFAULT, ClusterGeometry.forTile(w, h)) }
    }
}
