package com.andrerinas.openheadunit.vehicle

import com.andrerinas.openheadunit.testing.Property.forAll
import com.andrerinas.openheadunit.testing.floatIn
import com.andrerinas.openheadunit.testing.intIn
import com.andrerinas.openheadunit.testing.orNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.roundToInt

/**
 * #14 as properties: Maps arrived 3 to 4 points above its forecast until a start reserve was taken
 * off the energy sent, then short guided trips arrived about 2 points above it until only the part
 * the route spends was set aside. What the reserve must respect whatever the temperatures and trip.
 */
class StartReservePropertyTest {

    private data class Start(
        val climateOn: Boolean, val setC: Float?, val cabinC: Float?, val outsideC: Float?, val packC: Float?, val acOn: Boolean?,
    ) {
        fun fullWh() = StartReserve.fullWh(climateOn, setC, cabinC, outsideC, packC, acOn)
    }

    /** Temperatures as DriveStart lets them through. */
    private fun start(r: Random) = Start(
        r.nextBoolean(),
        r.orNull { r.floatIn(10f, 35f) },
        r.orNull { r.floatIn(-40f, 80f) },
        r.orNull { r.floatIn(-40f, 60f) },
        r.orNull { r.floatIn(-40f, 80f) },
        r.orNull { r.nextBoolean() },
    )

    @Test fun `the whole reserve is between 0 and its cap, and a colder pack never sets less aside`() {
        forAll({ r -> start(r) to r.floatIn(-40f, 80f) }, cases = 5_000) { (s, colder) ->
            assertTrue(s.fullWh() in 0..StartReserve.MAX_WH)
            val pack = s.packC ?: s.outsideC ?: return@forAll
            if (colder <= pack) assertTrue(s.copy(packC = colder).fullWh() >= s.fullWh())
        }
    }

    @Test fun `with the climate on, a cabin further from the setpoint never sets less aside`() {
        forAll({ r -> start(r).copy(climateOn = true, cabinC = r.floatIn(-40f, 80f)) to r.floatIn(0f, 30f) }, cases = 5_000) { (s, further) ->
            val set = s.setC ?: StartReserve.DEFAULT_SET_C
            val away = if (s.cabinC!! < set) s.cabinC - further else s.cabinC + further
            assertTrue(s.copy(cabinC = away).fullWh() >= s.fullWh())
        }
    }

    @Test fun `the air conditioning switched off never sets more aside, and changes nothing while the cabin is heated`() {
        forAll({ r -> start(r) }, cases = 5_000) { s ->
            val off = s.copy(acOn = false).fullWh()
            assertTrue(off <= s.copy(acOn = true).fullWh())
            assertEquals(s.copy(acOn = true).fullWh(), s.copy(acOn = null).fullWh())
            val cabin = s.cabinC ?: s.outsideC
            if (!s.climateOn || cabin == null || cabin <= (s.setC ?: StartReserve.DEFAULT_SET_C)) assertEquals(s.copy(acOn = true).fullWh(), off)
        }
    }

    @Test fun `what is left fades from the whole to nothing over 15 km or 15 min, never coming back`() {
        val gen = { r: Random -> Triple(r.intIn(0..StartReserve.MAX_WH), r.floatIn(-5f, 40f) to r.floatIn(-5f, 40f), r.floatIn(0f, 10f) to r.floatIn(0f, 10f)) }
        forAll(gen, cases = 5_000) { (full, at, later) ->
            val (km, min) = at
            val left = StartReserve.remainingWh(full, km, min)
            assertTrue(left in 0..full)
            assertTrue(StartReserve.remainingWh(full, km + later.first, min + later.second) <= left)
            if (km <= 0f && min <= 0f) assertEquals(full, left)
            if (km >= StartReserve.FADE_KM || min >= StartReserve.FADE_MIN) assertEquals(0, left)
        }
    }

    @Test fun `a share set aside is spent like the whole - never more left than from a cold start, never coming back`() {
        val gen = { r: Random ->
            Triple(r.intIn(0..StartReserve.MAX_WH) to r.floatIn(0f, 1f), r.floatIn(-5f, 40f) to r.floatIn(-5f, 40f), r.floatIn(0f, 10f) to r.floatIn(0f, 10f))
        }
        forAll(gen, cases = 5_000) { (reserve, at, later) ->
            val (full, share) = reserve
            val (km, min) = at
            val left = StartReserve.remainingWh(full, km, min, share)
            assertTrue(left in 0..full)
            assertTrue(left <= StartReserve.remainingWh(full, km, min))
            assertTrue(StartReserve.remainingWh(full, km + later.first, min + later.second, share) <= left)
            if (km <= 0f && min <= 0f) assertEquals((full * share).roundToInt(), left)
            // Spent at the pace of the whole: gone once the share of the 15 km or 15 min is done.
            if (km >= share * StartReserve.FADE_KM + 0.01f || min >= share * StartReserve.FADE_MIN + 0.01f) assertEquals(0, left)
        }
    }

    private data class Back(val left: Float, val offMin: Float, val onMin: Float, val longer: Float, val moreOn: Float, val moreLeft: Float)

    @Test fun `switched on again, the share is never above the time off in the last half hour nor above what the stop gives back`() {
        val gen = { r: Random ->
            Back(r.floatIn(0f, 1f), r.floatIn(0f, 45f), r.floatIn(0f, 30f), r.floatIn(0f, 30f), r.floatIn(0f, 30f), r.floatIn(0f, 1f))
        }
        forAll(gen, cases = 5_000) { c ->
            val share = StartReserve.shareAfterStop(c.left, c.offMin, c.onMin)
            val byTimeOff = 1f - c.onMin / StartReserve.COLD_AGAIN_MIN
            val byStop = c.left + c.offMin / StartReserve.COLD_AGAIN_MIN
            assertTrue(share in 0f..1f)
            // The lower of the two, and nothing else.
            assertEquals(minOf(byTimeOff, byStop, 1f), share, 0.0001f)
            // Never below what was left, unless the car was on for too long lately for that.
            assertTrue(share >= minOf(c.left, byTimeOff) - 0.0001f)
            // A longer stop and more left never set less aside; more time on never sets more.
            assertTrue(StartReserve.shareAfterStop(c.left, c.offMin + c.longer, c.onMin) >= share)
            assertTrue(StartReserve.shareAfterStop(c.left + c.moreLeft, c.offMin, c.onMin) >= share)
            assertTrue(StartReserve.shareAfterStop(c.left, c.offMin, c.onMin + c.moreOn) <= share)
            // Off for half an hour, the car is cold again: nothing was on in it, and the whole comes back.
            assertEquals(1f, StartReserve.shareAfterStop(c.left, StartReserve.COLD_AGAIN_MIN + c.longer, 0f), 0f)
        }
    }

    @Test fun `a guided route sets aside its share, never more than what is left, more for a longer route`() {
        val gen = { r: Random ->
            val full = r.intIn(0..StartReserve.MAX_WH)
            Triple(full to r.intIn(0..full), r.orNull { r.floatIn(-5f, 40f) }, r.floatIn(0f, 20f))
        }
        forAll(gen, cases = 5_000) { (reserve, route, longer) ->
            val (full, left) = reserve
            val within = StartReserve.withinRouteWh(full, left, route)
            assertTrue(within in 0..left)
            if (route == null || route < 0f) assertEquals(left, within)
            else {
                assertTrue(StartReserve.withinRouteWh(full, left, route + longer) >= within)
                assertTrue(StartReserve.routeShare(route) in 0f..1f)
                assertTrue(StartReserve.routeShare(route + longer) >= StartReserve.routeShare(route))
            }
        }
    }

    @Test fun `the share has no jump where short routes end`() {
        val below = StartReserve.routeShare(StartReserve.SHORT_KM - 0.001f)
        val at = StartReserve.routeShare(StartReserve.SHORT_KM)
        assertEquals(at, below, 0.001f)
        assertEquals(1f, StartReserve.routeShare(StartReserve.FADE_KM), 0f)
    }

    @Test fun `the energy sent is never below 1 Wh, and is the energy less the reserve when there is enough`() {
        forAll({ r -> r.intIn(-1_000..80_000) to r.intIn(0..StartReserve.MAX_WH) }, cases = 5_000) { (current, reserve) ->
            val sent = StartReserve.sentWh(current, reserve)
            assertTrue(sent >= 1)
            if (current - reserve >= 1) assertEquals(current - reserve, sent)
        }
    }
}
