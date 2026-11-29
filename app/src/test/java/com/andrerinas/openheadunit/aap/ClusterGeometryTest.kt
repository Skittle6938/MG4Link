package com.andrerinas.openheadunit.aap

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** #77: the cluster display declared so the phone draws exactly the tile's pixels, and the refusal guard. */
class ClusterGeometryTest {

    @Test fun `a 260 x 260 tile is drawn 480 x 480 in 800 x 480`() {
        val layout = ClusterGeometry.forTile(260, 260)
        assertEquals(ClusterGeometry.RES_800x480, layout.resolution)
        assertEquals(480, layout.contentWidth)
        assertEquals(480, layout.contentHeight)
        assertEquals(160, layout.contentLeft)
    }

    @Test fun `a 587 x 696 tile keeps its shape at 606 x 720 in 1280 x 720`() {
        val layout = ClusterGeometry.forTile(587, 696)
        assertEquals(ClusterGeometry.RES_1280x720, layout.resolution)
        assertEquals(606, layout.contentWidth)
        assertEquals(720, layout.contentHeight)
        assertEquals(606, layout.cropWidth)
    }

    @Test fun `margins are always even`() {
        for (w in 100..900 step 37) for (h in 100..700 step 41) {
            val layout = ClusterGeometry.forTile(w, h)
            assertEquals(0, layout.marginWidth % 2)
            assertEquals(0, layout.marginHeight % 2)
        }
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
