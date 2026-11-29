package com.andrerinas.openheadunit.aap

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** #77: the cluster display declared so the phone draws exactly the tile's pixels, and the refusal guard. */
class ClusterGeometryTest {

    @Test fun `a 260 x 260 tile is drawn at 260 x 260 in 800 x 480`() {
        val layout = ClusterGeometry.forTile(260, 260)
        assertEquals(ClusterGeometry.RES_800x480, layout.resolution)
        assertEquals(260, layout.contentWidth)
        assertEquals(260, layout.contentHeight)
        assertEquals(270, layout.contentLeft)
        assertEquals(110, layout.contentTop)
    }

    @Test fun `a 587 x 696 tall tile is declared 696 x 696 with narrower pixels`() {
        val layout = ClusterGeometry.forTile(587, 696)
        assertEquals(ClusterGeometry.RES_1280x720, layout.resolution)
        assertEquals(696, layout.contentWidth)
        assertEquals(696, layout.contentHeight)
        assertEquals(8433, layout.pixelAspectE4)
    }

    @Test fun `a 587 x 411 landscape tile stays in 800 x 480`() {
        val layout = ClusterGeometry.forTile(587, 411)
        assertEquals(ClusterGeometry.RES_800x480, layout.resolution)
        assertEquals(587, layout.contentWidth)
        assertEquals(411, layout.contentHeight)
    }

    @Test fun `square and wide tiles keep square pixels`() {
        assertEquals(10000, ClusterGeometry.forTile(260, 260).pixelAspectE4)
        assertEquals(10000, ClusterGeometry.forTile(587, 411).pixelAspectE4)
    }

    @Test fun `a tile larger than 1280 x 720 uses 1920 x 1080, still exact`() {
        val layout = ClusterGeometry.forTile(1400, 700)
        assertEquals(ClusterGeometry.RES_1920x1080, layout.resolution)
        assertEquals(1400, layout.contentWidth)
        assertEquals(700, layout.contentHeight)
    }

    @Test fun `no tile size, the default 1280 x 720 without margins`() {
        assertEquals(ClusterGeometry.DEFAULT, ClusterGeometry.forTile(0, 0))
    }

    @Test fun `the crop's texture coordinates, bottom-left origin`() {
        val uv = ClusterCrop.texCoords(800, 480, 270, 110, 260, 260)
        assertArrayEquals(floatArrayOf(0.3375f, 0.229166f, 0.6625f, 0.229166f, 0.3375f, 0.770833f, 0.6625f, 0.770833f), uv, 0.0001f)
    }

    @Test fun `two quick sessions that never open the cluster stop declaring it, any opening resets`() {
        val never = "declared, never opened"
        assertEquals(1, ClusterRefusals.next(0, never, 900))
        assertEquals(2, ClusterRefusals.next(1, never, 1_200))
        assertEquals(1, ClusterRefusals.next(1, never, 60_000))
        assertEquals(0, ClusterRefusals.next(1, "streamed", 1_000))
    }
}
