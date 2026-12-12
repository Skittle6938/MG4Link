package com.andrerinas.openheadunit.hud

import android.os.SystemClock
import com.andrerinas.openheadunit.vehicle.Mg4EnergyProvider
import com.andrerinas.openheadunit.vehicle.MapsEnergyForecast
import org.json.JSONArray
import org.json.JSONObject

/**
 * Maps' planned stops for other apps' guidance (NavigationUpdateIntent.EXTRA_ROUTE_STOPS): each
 * leg's distance and time, the battery on arrival and, at a charge, the battery to leave with and
 * the time it takes. From Maps' own battery forecast (0x8008); its energies are in the Wh MG4Link
 * sends, so a percent is one of them over the capacity sent. Never logged: the names are places.
 */
internal object RouteStops {
    /** The stops of the last fresh forecast, or null without one or without the car's capacity. */
    fun current(
        lines: List<String>?,
        nowMs: Long = SystemClock.elapsedRealtime(),
        capacityWh: Int? = Mg4EnergyProvider.snapshot()?.capacityWh,
    ): String? {
        val forecast = MapsEnergyForecast.current(nowMs) ?: return null
        return json(forecast, capacityWh ?: return null, lines.orEmpty())
    }

    /**
     * [lines] are the route's destination lines as Maps sends them, two per stop (its name, then
     * its address): a stop's name is the first of its two, when Maps sent them all.
     */
    fun json(forecast: MapsEnergyForecast.Forecast, capacityWh: Int, lines: List<String>): String? {
        if (forecast.stops.isEmpty() || capacityWh <= 0) return null
        val named = lines.size >= forecast.stops.size * 2
        val stops = JSONArray()
        forecast.stops.forEachIndexed { i, stop ->
            val o = JSONObject()
            stop.arrival?.let { a ->
                o.put("leg_meters", a.meters)
                a.seconds?.let { o.put("leg_seconds", it) }
                MapsEnergyForecast.percent(a.energyWh, capacityWh)?.let { o.put("arrival_percent", it) }
            }
            o.put("destination", i == forecast.stops.lastIndex)
            if (named) {
                lines[i * 2].takeIf { it.isNotBlank() }?.let { o.put("name", it) }
                lines[i * 2 + 1].takeIf { it.isNotBlank() }?.let { o.put("address", it) }
            }
            stop.charging?.let { c ->
                val charge = JSONObject()
                c.minDepartureWh?.let { wh -> MapsEnergyForecast.percent(wh, capacityWh)?.let { charge.put("departure_percent", it) } }
                c.chargeSeconds?.let { charge.put("charge_seconds", it) }
                c.maxPowerW?.let { charge.put("max_power_kw", (it + 500) / 1000) }
                o.put("charge", charge)
            }
            stops.put(o)
        }
        return JSONObject().put("v", 1).put("stops", stops).toString()
    }
}
