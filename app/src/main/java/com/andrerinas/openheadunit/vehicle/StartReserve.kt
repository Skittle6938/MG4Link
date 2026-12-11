package com.andrerinas.openheadunit.vehicle

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Energy set aside at the start of a drive, taken off the energy left sent to Google Maps (field
 * 1.3): bringing the cabin and the battery to temperature costs about the same whatever the trip,
 * so it shows as a fixed offset. On 3 routes from 89 % at 13 °C (2026-11-17), Maps forecast 3 to 4
 * points more at arrival than ABRP whatever the distance (83/80, 66/62, 6/3): 0.9 kWh then.
 *
 * Worked out from the temperatures when the car is switched on, not when guidance starts:
 * [BASE_WH], plus the cabin (only while the climate is on, and to cool it the A/C too, read live)
 * and the battery (pack under [PACK_COLD_C]), capped at [MAX_WH]. It fades with what the drive has already done: [FADE_KM] or [FADE_MIN],
 * whichever comes first, so guidance started in a warm car, or later on, sets nothing aside. A car
 * switched on again within [COLD_AGAIN_MIN] of its last drive sets only a share of it aside
 * ([shareAfterStop]).
 * Theoretical figures except the 0.9 kWh at 13 °C, to be checked this winter, and the cooling: on
 * a 125 km drive at 29 to 35 °C with the climate on (#14, 2026-12-09) the car was at most 0.26 kWh
 * above the steady model, after 5 km, where 50 Wh per degree set 750 Wh aside; 15 Wh per degree
 * sets 435 Wh aside there.
 */
object StartReserve {
    const val BASE_WH = 300
    const val HEAT_WH_PER_C = 75f

    /**
     * Heating without a heat pump (Standard, Comfort) costs this much more: about what the climate
     * rows of [Mg4MapsEnergyModel] have between the two, 1.4 to 1.6 from -10 to 10 °C.
     */
    const val NO_HEAT_PUMP_FACTOR = 1.5f
    const val COOL_WH_PER_C = 15f
    const val PACK_WH_PER_C = 100f
    const val PACK_COLD_C = 5f
    const val DEFAULT_SET_C = 21f
    const val MAX_WH = 3_500
    const val FADE_KM = 15f
    const val FADE_MIN = 15f

    /**
     * The whole reserve, from the temperatures when the car was switched on. [cabinC] stands in
     * for nothing: without it the outside temperature is used, and without a setpoint 21 °C.
     * [acOn] false is the fan alone, which cools nothing; null (unreadable) is taken as on.
     * [heatPump] false heats with a resistance, [NO_HEAT_PUMP_FACTOR] times the energy.
     */
    fun fullWh(
        climateOn: Boolean, setC: Float?, cabinC: Float?, outsideC: Float?, packC: Float?, acOn: Boolean? = null,
        heatPump: Boolean = true,
    ): Int {
        var wh = BASE_WH.toFloat()
        val cabin = cabinC ?: outsideC
        if (climateOn && cabin != null) {
            val diff = (setC ?: DEFAULT_SET_C) - cabin
            wh += when {
                diff > 0f -> HEAT_WH_PER_C * diff * if (heatPump) 1f else NO_HEAT_PUMP_FACTOR
                acOn == false -> 0f
                else -> COOL_WH_PER_C * -diff
            }
        }
        val pack = packC ?: outsideC
        if (pack != null && pack < PACK_COLD_C) wh += PACK_WH_PER_C * (PACK_COLD_C - pack)
        return wh.roundToInt().coerceIn(0, MAX_WH)
    }

    /**
     * What is left of [fullWh] after [km] and [minutes] since the car was switched on with [share]
     * of it set aside: the whole for a cold car, less when it was on shortly before
     * ([shareAfterStop]).
     */
    fun remainingWh(fullWh: Int, km: Float, minutes: Float, share: Float = 1f): Int =
        (fullWh * leftShare(share, km, minutes)).roundToInt().coerceIn(0, fullWh)

    /** The share of the whole reserve left of [share] after [km] and [minutes]: the whole is spent over [FADE_KM] or [FADE_MIN]. */
    fun leftShare(share: Float, km: Float, minutes: Float): Float {
        val done = max(km.coerceAtLeast(0f) / FADE_KM, minutes.coerceAtLeast(0f) / FADE_MIN)
        return (share.coerceIn(0f, 1f) - done).coerceAtLeast(0f)
    }

    /**
     * The share of the whole reserve to set aside when the car is switched on again less than
     * [COLD_AGAIN_MIN] after it was last on: still partly at temperature, it needs less.
     *
     * In proportion to the time it was off in the last [COLD_AGAIN_MIN], of which it was on for
     * [onMinutes]: nothing out of 30 minutes of driving, half after 15 minutes of it whenever in
     * that half hour, five sixths after a 5 minute trip.
     *
     * And no more than the stop can have cost: what was left when the car went off ([leftShare])
     * plus what the stop gives back, the whole in [COLD_AGAIN_MIN]. Switched off and on again at
     * once, the car is as warm as it was: without this, 15 minutes of driving, whose reserve is
     * spent, would set half of it aside again at the first stop of a few seconds.
     */
    fun shareAfterStop(leftShare: Float, offMinutes: Float, onMinutes: Float): Float {
        val byTimeOff = 1f - onMinutes.coerceIn(0f, COLD_AGAIN_MIN) / COLD_AGAIN_MIN
        val byStop = leftShare.coerceIn(0f, 1f) + offMinutes.coerceAtLeast(0f) / COLD_AGAIN_MIN
        return min(byTimeOff, byStop).coerceIn(0f, 1f)
    }

    /** Off for this long, the car is as cold as one that was not driven: the whole reserve again. */
    const val COLD_AGAIN_MIN = 30f

    /**
     * With a route of [routeKm] left (guidance on), only the part of the reserve that the drive
     * spends before arriving: the reserve is spent at [fullWh] / [FADE_KM] per km, so a 4 km trip
     * spends 4/15 of it. Without it, a short guided trip arrived about 2 points above the forecast
     * (#14). [remainingWh] stays the ceiling.
     *
     * Under [SHORT_KM] the share falls faster, by (km / [SHORT_KM])²: on very short trips Maps
     * still arrived above its forecast (2 km: 2 % of the reserve instead of 13 %, 4 km: 17 % instead
     * of 27 %; from 5 km on nothing changes).
     */
    fun withinRouteWh(fullWh: Int, remainingWh: Int, routeKm: Float?): Int {
        if (routeKm == null || routeKm < 0f) return remainingWh
        return (fullWh * routeShare(routeKm)).roundToInt().coerceIn(0, remainingWh)
    }

    /** Share of the reserve a guided route of [routeKm] spends. */
    fun routeShare(routeKm: Float): Float {
        val share = (routeKm / FADE_KM).coerceIn(0f, 1f)
        if (routeKm >= SHORT_KM) return share
        val f = routeKm / SHORT_KM
        return share * f * f
    }

    /** Below this, a guided route sets aside even less than its distance share (#14). */
    const val SHORT_KM = 5f

    /** The energy left to send: [currentWh] less [reserveWh], never below 1 Wh. */
    fun sentWh(currentWh: Int, reserveWh: Int): Int = (currentWh - reserveWh).coerceAtLeast(1)
}
