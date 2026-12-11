package com.andrerinas.openheadunit.vehicle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StartReserveTest {
    @Test
    fun `0,9 kWh at 13 degrees with the heating on, as measured against ABRP`() {
        assertEquals(900, StartReserve.fullWh(climateOn = true, setC = 21f, cabinC = 13f, outsideC = 13f, packC = 15f))
    }

    @Test
    fun `climate off or the cabin already at the setpoint gives the base only`() {
        assertEquals(300, StartReserve.fullWh(climateOn = false, setC = 21f, cabinC = 13f, outsideC = 13f, packC = 15f))
        assertEquals(300, StartReserve.fullWh(climateOn = true, setC = 21f, cabinC = 21f, outsideC = 13f, packC = 15f))
    }

    @Test
    fun `cooling costs less per degree than heating`() {
        assertEquals(510, StartReserve.fullWh(climateOn = true, setC = 21f, cabinC = 35f, outsideC = 30f, packC = 30f))
    }

    @Test
    fun `a hot start covers what the road showed and stays under one point of a 51 kWh pack`() {
        // #14, 2026-12-09: 125 km at 29 to 35 °C with the climate on, cabin and setpoint not readable.
        // The car was at most 0.26 kWh above the steady model, after 5 km; 47.25 kWh were sent.
        val reserve = StartReserve.fullWh(climateOn = true, setC = null, cabinC = null, outsideC = 30f, packC = null)
        assertEquals(435, reserve)
        assertTrue(reserve >= 260)
        assertTrue(reserve * 100.0 / 47_250 < 1.0)
    }

    @Test
    fun `with the air conditioning off the fan cools nothing, heating does not need it`() {
        assertEquals(300, StartReserve.fullWh(climateOn = true, setC = null, cabinC = null, outsideC = 30f, packC = null, acOn = false))
        assertEquals(435, StartReserve.fullWh(climateOn = true, setC = null, cabinC = null, outsideC = 30f, packC = null, acOn = true))
        assertEquals(900, StartReserve.fullWh(climateOn = true, setC = 21f, cabinC = 13f, outsideC = 13f, packC = 15f, acOn = false))
    }

    @Test
    fun `a cold pack adds its own share`() {
        // -5 °C: cabin 26 °C to heat (1 950 Wh) and the pack 10 °C under 5 °C (1 000 Wh).
        assertEquals(3_250, StartReserve.fullWh(climateOn = true, setC = 21f, cabinC = -5f, outsideC = -5f, packC = -5f))
    }

    @Test
    fun `capped at 3,5 kWh`() {
        assertEquals(3_500, StartReserve.fullWh(climateOn = true, setC = 22f, cabinC = -15f, outsideC = -15f, packC = -15f))
    }

    @Test
    fun `without the cabin or the pack, the outside temperature stands in, and 21 degrees for the setpoint`() {
        assertEquals(900, StartReserve.fullWh(climateOn = true, setC = null, cabinC = null, outsideC = 13f, packC = null))
        assertEquals(300 + 75 * 21 + 500, StartReserve.fullWh(climateOn = true, setC = null, cabinC = null, outsideC = 0f, packC = null))
    }

    @Test
    fun `it fades over 15 km or 15 minutes, whichever comes first`() {
        assertEquals(900, StartReserve.remainingWh(900, 0f, 0f))
        assertEquals(450, StartReserve.remainingWh(900, 7.5f, 2f))
        assertEquals(450, StartReserve.remainingWh(900, 1f, 7.5f))
        assertEquals(0, StartReserve.remainingWh(900, 15f, 3f))
        // Guidance started in a car that has been on for 20 minutes: nothing.
        assertEquals(0, StartReserve.remainingWh(900, 0f, 20f))
    }

    @Test
    fun `without a heat pump the cabin costs half as much again to heat, nothing more to cool`() {
        // 5 °C to 21 °C: 16 degrees at 75 Wh with a heat pump, at 112.5 Wh with a resistance; the cold pack apart.
        assertEquals(1500, StartReserve.fullWh(true, null, null, 5f, null))
        assertEquals(2100, StartReserve.fullWh(true, null, null, 5f, null, heatPump = false))
        assertEquals(300, StartReserve.fullWh(false, null, null, 5f, null, heatPump = false))
        assertEquals(StartReserve.fullWh(true, null, null, 30f, null), StartReserve.fullWh(true, null, null, 30f, null, heatPump = false))
        assertEquals(1.5f, StartReserve.NO_HEAT_PUMP_FACTOR, 0f)
    }

    @Test
    fun `switched on with a share of the reserve, that share is spent at the pace of the whole`() {
        // Half of 900 Wh set aside: gone in half the distance or half the time.
        assertEquals(450, StartReserve.remainingWh(900, 0f, 0f, share = 0.5f))
        assertEquals(225, StartReserve.remainingWh(900, 3.75f, 1f, share = 0.5f))
        assertEquals(225, StartReserve.remainingWh(900, 1f, 3.75f, share = 0.5f))
        assertEquals(0, StartReserve.remainingWh(900, 7.5f, 1f, share = 0.5f))
        assertEquals(0, StartReserve.remainingWh(900, 0f, 7.5f, share = 0.5f))
        assertEquals(0.3f, StartReserve.leftShare(0.5f, 3f, 1f), 0.0001f)
    }

    @Test
    fun `switched on again, the share follows the time the car was off in the last half hour`() {
        // Out of 30 minutes of driving: nothing.
        assertEquals(0f, StartReserve.shareAfterStop(leftShare = 0f, offMinutes = 0f, onMinutes = 30f), 0f)
        // 15 minutes of driving a quarter of an hour ago: half.
        assertEquals(0.5f, StartReserve.shareAfterStop(leftShare = 0f, offMinutes = 15f, onMinutes = 15f), 0f)
        // A 5 minute trip a quarter of an hour ago, which spent a third of the reserve: five sixths.
        assertEquals(0.8333f, StartReserve.shareAfterStop(leftShare = 0.6667f, offMinutes = 15f, onMinutes = 5f), 0.0001f)
        // Off for half an hour: the whole again, whatever was left.
        assertEquals(1f, StartReserve.shareAfterStop(leftShare = 0f, offMinutes = 30f, onMinutes = 0f), 0f)
        assertEquals(30f, StartReserve.COLD_AGAIN_MIN, 0f)
    }

    @Test
    fun `a stop gives back no more than its length, the whole reserve in half an hour`() {
        // 15 minutes of driving and 3 minutes off: a tenth, not the half that the time off in the last 30 minutes allows.
        assertEquals(0.1f, StartReserve.shareAfterStop(leftShare = 0f, offMinutes = 3f, onMinutes = 15f), 0.0001f)
        // Switched off and on again at once: what was left, as if it had not been.
        assertEquals(0.4f, StartReserve.shareAfterStop(leftShare = 0.4f, offMinutes = 0f, onMinutes = 9f), 0f)
    }

    @Test
    fun `about 2 points of a 45,9 kWh battery at the start, never below 1 Wh`() {
        val current = (45_933 * 0.89).toInt()
        assertEquals(87.0, StartReserve.sentWh(current, 900) * 100.0 / 45_933, 0.1)
        assertEquals(1, StartReserve.sentWh(500, 900))
    }

    @Test
    fun `a short guided trip sets aside only what it spends`() {
        // 4 km to go: 4/15 of 900 Wh.
        assertEquals(154, StartReserve.withinRouteWh(900, 900, 4f))
        // A longer route, or no guidance: what is left of the reserve.
        assertEquals(900, StartReserve.withinRouteWh(900, 900, 40f))
        assertEquals(450, StartReserve.withinRouteWh(900, 450, 40f))
        assertEquals(900, StartReserve.withinRouteWh(900, 900, null))
        assertEquals(0, StartReserve.withinRouteWh(900, 900, 0f))
    }

    @Test fun `short guided routes set aside even less, from 5 km nothing changes`() {
        assertEquals(0.0213f, StartReserve.routeShare(2f), 0.0005f)
        assertEquals(0.1707f, StartReserve.routeShare(4f), 0.0005f)
        assertEquals(0.3333f, StartReserve.routeShare(5f), 0.0005f)
        assertEquals(0.6667f, StartReserve.routeShare(10f), 0.0005f)
    }
}
