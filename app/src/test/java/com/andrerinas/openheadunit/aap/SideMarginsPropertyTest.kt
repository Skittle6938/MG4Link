package com.andrerinas.openheadunit.aap

import com.andrerinas.openheadunit.testing.Property.forAll
import com.andrerinas.openheadunit.testing.intIn
import com.andrerinas.openheadunit.testing.oneOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * #69 and #99 as properties: any run of requests from several apps leaves the margins a plain
 * model gives (the widest request on each side, capped at a third of the screen), and says that
 * they changed exactly when they did.
 */
class SideMarginsPropertyTest {

    @After fun reset() = SideMargins.clear()

    private data class Request(val owner: String, val side: SideMargins.Side, val px: Int)

    @Test fun `any run of requests gives the widest per side, capped, and reports each change`() {
        val gen = { r: Random ->
            r.oneOf(listOf(1920, 1280, 0)) to List(r.intIn(1..30)) {
                Request(r.oneOf(listOf("a", "b", "c")), r.oneOf(SideMargins.Side.values().toList()), r.intIn(-50..1_000))
            }
        }
        forAll(gen, cases = 3_000) { (screen, requests) ->
            SideMargins.clear()
            val model = mutableMapOf<Pair<String, SideMargins.Side>, Int>()
            fun expected(): Pair<Int, Int> {
                val cap = if (screen > 0) screen / SideMargins.MAX_FRACTION else 0
                fun side(s: SideMargins.Side) = (model.filterKeys { it.second == s }.values.maxOrNull() ?: 0).coerceIn(0, cap)
                return side(SideMargins.Side.LEFT) to side(SideMargins.Side.RIGHT)
            }
            for (req in requests) {
                val before = expected()
                if (req.px <= 0) model.remove(req.owner to req.side) else model[req.owner to req.side] = req.px
                assertEquals(expected() != before, SideMargins.request(req.owner, req.side, req.px, screen))
                assertEquals(expected(), SideMargins.effective(screen))
            }
        }
    }

    @Test fun `screen pixels to video pixels keep the ends and the order`() {
        forAll({ r -> Triple(r.intIn(1..3_000), r.intIn(1..3_000), r.intIn(0..3_000) to r.intIn(0..3_000)) }, cases = 5_000) { (screen, video, px) ->
            val (a, b) = px
            assertEquals(0, SideMargins.toVideoPx(0, screen, video))
            assertEquals(video, SideMargins.toVideoPx(screen, screen, video))
            assertTrue(SideMargins.toVideoPx(minOf(a, b), screen, video) <= SideMargins.toVideoPx(maxOf(a, b), screen, video))
        }
    }
}
