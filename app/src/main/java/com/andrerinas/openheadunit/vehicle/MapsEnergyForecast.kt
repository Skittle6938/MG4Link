package com.andrerinas.openheadunit.vehicle

import android.os.SystemClock
import com.andrerinas.openheadunit.aap.protocol.proto.NavigationStatus
import kotlin.math.roundToInt

/**
 * Google Maps' own battery forecast for the route under guidance: sent about once a minute on the
 * navigation channel (0x8008), only to head units that ask the phone for a protocol version above
 * 5.0. Its energies are in the Wh of the energy model MG4Link sends Maps (the start reserve already
 * taken off the energy left), so a percent is one of them over the capacity sent. Distances and
 * times are per leg, from the stop before. Kept in memory only.
 */
object MapsEnergyForecast {
    /** Maps sends one a minute: older than this, guidance stopped or the link dropped. */
    const val FRESH_MS = 150_000L

    /** Distance, energy left on arrival (0 when Maps leaves it out) and time, of a leg. */
    data class AtDistance(val meters: Int, val energyWh: Int, val seconds: Int?)

    /** A charge Maps plans: the energy to leave with, the station's power and the time it takes. */
    data class Charging(val minDepartureWh: Int?, val maxPowerW: Int?, val chargeSeconds: Int?)

    /** A stop left on the route; [charging] null when it is not a charge. */
    data class Stop(val arrival: AtDistance?, val charging: Charging?)

    data class Forecast(
        val nextStop: AtDistance?,
        val toEmpty: AtDistance?,
        val nextCharging: Charging?,
        val stops: List<Stop>,
        val atMs: Long,
    ) {
        /** Maps plans a charge at the next stop. */
        val chargeAtNextStop: Boolean get() = stops.firstOrNull()?.charging != null

        /** The next stop is the destination: no stop left after it. */
        val nextStopIsDestination: Boolean get() = stops.size <= 1

        /** The charges Maps plans on the route. */
        val chargingStops: Int get() = stops.count { it.charging != null }

        /** The energy left at the destination, the last stop. */
        val destinationWh: Int? get() = stops.lastOrNull()?.arrival?.energyWh

        /** The distance to the destination, every leg added. */
        val totalMeters: Int get() = stops.sumOf { it.arrival?.meters ?: 0 }
    }

    @Volatile private var latest: Forecast? = null

    /**
     * A forecast as Maps sent it, or null for an empty one: Maps sends one before its forecast is
     * ready, and after a route changes.
     */
    fun from(message: NavigationStatus.VehicleEnergyForecast, nowMs: Long): Forecast? {
        if (!message.hasForecast()) return null
        val f = message.forecast
        if (!f.hasEnergyAtNextStop() && f.stopDetailsCount == 0) return null
        return Forecast(
            nextStop = if (f.hasEnergyAtNextStop()) arrival(f.energyAtNextStop) else null,
            toEmpty = if (f.hasDistanceToEmpty()) atDistance(f.distanceToEmpty) else null,
            nextCharging = if (f.hasNextChargingStop()) charging(f.nextChargingStop) else null,
            stops = f.stopDetailsList.map { s ->
                Stop(
                    if (s.hasExpectedArrivalEnergy()) arrival(s.expectedArrivalEnergy) else null,
                    if (s.hasChargingInfo()) charging(s.chargingInfo) else null,
                )
            },
            atMs = nowMs,
        )
    }

    /** An arrival with no energy in it is no forecast: shown as 0 %, it would read as an empty battery. */
    private fun arrival(e: NavigationStatus.EnergyAtDistance): AtDistance? =
        if (e.hasArrivalBatteryEnergyWh()) atDistance(e) else null

    private fun atDistance(e: NavigationStatus.EnergyAtDistance) = AtDistance(
        meters = if (e.hasDistanceMeters()) e.distanceMeters else 0,
        energyWh = if (e.hasArrivalBatteryEnergyWh()) e.arrivalBatteryEnergyWh.coerceAtLeast(0) else 0,
        seconds = if (e.hasTimeToArrivalSeconds()) e.timeToArrivalSeconds else null,
    )

    private fun charging(c: NavigationStatus.ChargingStationDetails) = Charging(
        minDepartureWh = if (c.hasMinDepartureEnergyWh()) c.minDepartureEnergyWh else null,
        maxPowerW = if (c.hasMaxRatedPowerWatts()) c.maxRatedPowerWatts else null,
        chargeSeconds = if (c.hasEstimatedChargingTimeSeconds()) c.estimatedChargingTimeSeconds else null,
    )

    /**
     * Keeps the forecast Maps just sent and returns what is kept. Maps sends an empty one while it
     * works a new one out, at the start of guidance and within a minute of each new model, and one
     * of another quality than [QUALITY_NEW] right after (the forecast of an hour before, quality 2,
     * 12 Dec 2026): both leave the last forecast in place, so nothing shown or decided from it
     * blinks for the second it takes. Guidance ending clears it ([clear]).
     */
    fun onMessage(message: NavigationStatus.VehicleEnergyForecast, nowMs: Long = SystemClock.elapsedRealtime()): Forecast? {
        val f = message.forecast
        if (message.hasForecast() && f.hasForecastQuality() && f.forecastQuality != QUALITY_NEW) return latest
        return from(message, nowMs)?.also { latest = it } ?: latest
    }

    /** The forecast_quality of every forecast Maps worked out for the route as it is. */
    private const val QUALITY_NEW = 1

    /** The last forecast, if Maps sent it in the last [FRESH_MS]. */
    fun current(nowMs: Long = SystemClock.elapsedRealtime()): Forecast? =
        latest?.takeIf { nowMs - it.atMs in 0..FRESH_MS }

    /** Guidance ended: the forecast goes with it. */
    fun clear() {
        latest = null
    }

    /** [wh] as a percent of [capacityWh], the capacity sent to Maps. */
    fun percent(wh: Int, capacityWh: Int): Int? =
        if (capacityWh <= 0) null else (wh * 100.0 / capacityWh).roundToInt().coerceIn(0, 100)

    /** One line of figures for the log, never a place: logs are posted on GitHub. */
    fun summary(f: Forecast, capacityWh: Int): String {
        fun pct(wh: Int?) = wh?.let { percent(it, capacityWh) }?.let { "$it %" } ?: "?"
        val next = f.nextStop?.let { "${it.meters / 1000} km, ${pct(it.energyWh)}" } ?: "-"
        val charges = f.stops.mapNotNull { it.charging }.joinToString { c ->
            "to ${pct(c.minDepartureWh)} at ${c.maxPowerW?.div(1000) ?: "?"} kW in ${c.chargeSeconds?.div(60) ?: "?"} min"
        }
        return "next stop $next" + (if (f.chargeAtNextStop) " (charge)" else "") +
            ", destination ${f.totalMeters / 1000} km, ${pct(f.destinationWh)}" +
            ", range ${f.toEmpty?.meters?.div(1000) ?: "?"} km" +
            ", ${f.chargingStops} charge(s)" + if (charges.isNotEmpty()) ": $charges" else ""
    }
}
