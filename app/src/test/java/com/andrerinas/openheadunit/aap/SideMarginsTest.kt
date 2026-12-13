package com.andrerinas.openheadunit.aap

import com.andrerinas.openheadunit.aap.protocol.MainUiConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SideMarginsTest {
    private val screen = 1920

    @After fun reset() = SideMargins.clear()

    @Test fun `a request reserves its side`() {
        assertTrue(SideMargins.request("chargepilot", SideMargins.Side.RIGHT, 480, screen))
        assertEquals(0 to 480, SideMargins.effective(screen))
    }

    @Test fun `the widest request on a side wins and 0 only withdraws its own`() {
        SideMargins.request("a", SideMargins.Side.RIGHT, 480, screen)
        SideMargins.request("b", SideMargins.Side.RIGHT, 300, screen)
        assertEquals(0 to 480, SideMargins.effective(screen))
        SideMargins.request("a", SideMargins.Side.RIGHT, 0, screen)
        assertEquals(0 to 300, SideMargins.effective(screen))
    }

    @Test fun `left and right are independent`() {
        SideMargins.request("a", SideMargins.Side.LEFT, 200, screen)
        SideMargins.request("b", SideMargins.Side.RIGHT, 480, screen)
        assertEquals(200 to 480, SideMargins.effective(screen))
    }

    @Test fun `no side takes more than a third of the screen`() {
        SideMargins.request("a", SideMargins.Side.RIGHT, 1500, screen)
        assertEquals(0 to 640, SideMargins.effective(screen))
    }

    @Test fun `repeating the same request changes nothing`() {
        SideMargins.request("a", SideMargins.Side.RIGHT, 480, screen)
        assertFalse(SideMargins.request("a", SideMargins.Side.RIGHT, 480, screen))
    }

    @Test fun `screen pixels convert to the video's width`() {
        assertEquals(480, SideMargins.toVideoPx(480, 1920, 1920))
        assertEquals(320, SideMargins.toVideoPx(480, 1920, 1280))
        assertEquals(0, SideMargins.toVideoPx(480, 0, 1280))
    }

    /** #105: an update without strips sends what the session started with, odd margins included. */
    @Test fun `without strips an update sends the margins the session started with`() {
        for ((w, h) in listOf(0 to 0, 0 to 360, 0 to 293, 0 to 213, 1 to 361, 240 to 0, 37 to 101)) {
            val start = MainUiConfig.fromVideoMargins(w, h).margins
            assertEquals(
                "margins $w x $h",
                listOf(start.left, start.top, start.right, start.bottom),
                SideMargins.uiMargins(w, h, 0 to 0, 1920, 1920 - w).toList(),
            )
        }
    }

    @Test fun `strips widen the sides only`() {
        // 1280 x 720 video with the top bar visible: 293 pixels of height margin, the odd one at the top.
        assertEquals(listOf(0, 147, 320, 146), SideMargins.uiMargins(0, 293, 0 to 480, 1920, 1280).toList())
    }
}
