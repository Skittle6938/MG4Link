package com.andrerinas.openheadunit.aap

import org.junit.Assert.assertEquals
import org.junit.Test

/** #77: the cluster display declared with the tile's shape, and the refusal guard. */
class ClusterGeometryTest {

    @Test fun `a 260 x 260 tile is a square in 800 x 480`() {
        val layout = ClusterGeometry.forTile(260, 260)
        assertEquals(ClusterGeometry.RES_800x480, layout.resolution)
        assertEquals(480, layout.contentWidth)
        assertEquals(480, layout.contentHeight)
        assertEquals(320, layout.marginWidth)
        assertEquals(0, layout.marginHeight)
    }

    @Test fun `a wide tile keeps the width and loses height`() {
        val layout = ClusterGeometry.forTile(600, 200)
        assertEquals(ClusterGeometry.RES_800x480, layout.resolution)
        assertEquals(800, layout.contentWidth)
        assertEquals(266, layout.contentHeight)
    }

    @Test fun `a tile larger than 800 x 480 uses 1280 x 720`() {
        val layout = ClusterGeometry.forTile(900, 500)
        assertEquals(ClusterGeometry.RES_1280x720, layout.resolution)
        assertEquals(1280, layout.contentWidth)
        assertEquals(710, layout.contentHeight)
    }

    @Test fun `no tile size, the default 1280 x 720 without margins`() {
        assertEquals(ClusterGeometry.DEFAULT, ClusterGeometry.forTile(0, 0))
    }

    @Test fun `two quick sessions that never open the cluster stop declaring it, any opening resets`() {
        val never = "declared, never opened"
        assertEquals(1, ClusterRefusals.next(0, never, 900))
        assertEquals(2, ClusterRefusals.next(1, never, 1_200))
        assertEquals(1, ClusterRefusals.next(1, never, 60_000))
        assertEquals(0, ClusterRefusals.next(1, "streamed", 1_000))
    }
}
