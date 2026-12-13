package com.andrerinas.openheadunit.hud

import android.os.SystemClock
import com.andrerinas.openheadunit.vehicle.Mg4EnergyProvider
import com.andrerinas.openheadunit.vehicle.MapsEnergyForecast
import org.json.JSONArray
import org.json.JSONObject

/**
 * Maps' planned stops for other apps' guidance (NavigationUpdateIntent.EXTRA_ROUTE_STOPS) and the
 * cluster's advanced guidance: each leg's distance and time, the battery on arrival and, at a
 * charge, the battery to leave with and the time it takes. From Maps' own battery forecast
 * (0x8008); its energies are in the Wh MG4Link sends, so a percent is one of them over the capacity
 * sent. Never logged: the names are places.
 */
internal object RouteStops {
    data class Charge(val departurePercent: Int?, val chargeSeconds: Int?, val maxPowerKw: Int?)

    data class Stop(
        val legMeters: Int?,
        val legSeconds: Int?,
        val arrivalPercent: Int?,
        val destination: Boolean,
        val name: String?,
        val address: String?,
        val charge: Charge?,
    )

    /** The stops of the last fresh forecast, or null without one or without the car's capacity. */
    fun currentStops(
        lines: List<String>?,
        nowMs: Long = SystemClock.elapsedRealtime(),
        capacityWh: Int? = Mg4EnergyProvider.snapshot()?.capacityWh,
    ): List<Stop>? {
        val forecast = MapsEnergyForecast.current(nowMs) ?: return null
        return stops(forecast, capacityWh ?: return null, lines.orEmpty())
    }

    /** [currentStops] as the broadcast's JSON. */
    fun current(lines: List<String>?, nowMs: Long = SystemClock.elapsedRealtime()): String? =
        currentStops(lines, nowMs)?.let(::json)

    /**
     * [lines] are the route's destination lines as Maps sends them, two per stop (its name, then
     * its address), used when Maps sent them all.
     */
    fun stops(forecast: MapsEnergyForecast.Forecast, capacityWh: Int, lines: List<String>): List<Stop>? {
        if (forecast.stops.isEmpty() || capacityWh <= 0) return null
        val named = lines.size >= forecast.stops.size * 2
        return forecast.stops.mapIndexed { i, stop ->
            Stop(
                legMeters = stop.arrival?.meters,
                legSeconds = stop.arrival?.seconds,
                arrivalPercent = stop.arrival?.let { MapsEnergyForecast.percent(it.energyWh, capacityWh) },
                destination = i == forecast.stops.lastIndex,
                name = if (named) lines[i * 2].takeIf { it.isNotBlank() } else null,
                address = if (named) lines[i * 2 + 1].takeIf { it.isNotBlank() } else null,
                charge = stop.charging?.let { c ->
                    Charge(c.minDepartureWh?.let { MapsEnergyForecast.percent(it, capacityWh) }, c.chargeSeconds,
                        c.maxPowerW?.let { (it + 500) / 1000 })
                },
            )
        }
    }

    fun json(forecast: MapsEnergyForecast.Forecast, capacityWh: Int, lines: List<String>): String? =
        stops(forecast, capacityWh, lines)?.let(::json)

    fun json(stops: List<Stop>): String {
        val array = JSONArray()
        for (s in stops) {
            val o = JSONObject()
            s.legMeters?.let { o.put("leg_meters", it) }
            s.legSeconds?.let { o.put("leg_seconds", it) }
            s.arrivalPercent?.let { o.put("arrival_percent", it) }
            o.put("destination", s.destination)
            s.name?.let { o.put("name", it) }
            s.address?.let { o.put("address", it) }
            s.charge?.let { c ->
                val charge = JSONObject()
                c.departurePercent?.let { charge.put("departure_percent", it) }
                c.chargeSeconds?.let { charge.put("charge_seconds", it) }
                c.maxPowerKw?.let { charge.put("max_power_kw", it) }
                o.put("charge", charge)
            }
            array.put(o)
        }
        return JSONObject().put("v", 1).put("stops", array).toString()
    }
}
