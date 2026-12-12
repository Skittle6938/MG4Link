package com.andrerinas.openheadunit.hud

import com.andrerinas.openheadunit.vehicle.MapsEnergyForecast
import com.andrerinas.openheadunit.vehicle.MapsEnergyForecast.AtDistance
import com.andrerinas.openheadunit.vehicle.MapsEnergyForecast.Charging
import com.andrerinas.openheadunit.vehicle.MapsEnergyForecast.Stop
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [28])
class RouteStopsTest {
    private val capacity = 50_000

    private fun forecast(vararg stops: Stop) =
        MapsEnergyForecast.Forecast(stops.firstOrNull()?.arrival, null, null, stops.toList(), 0L)

    @Test fun `a charge then the destination, with times, batteries and names`() {
        val json = RouteStops.json(forecast(
            Stop(AtDistance(120_000, 6_000, 4_200), Charging(minDepartureWh = 35_000, maxPowerW = 150_400, chargeSeconds = 1_500)),
            Stop(AtDistance(90_000, 10_000, 3_300), null),
        ), capacity, listOf("Aire de test", "A6, km 100", "Gare de Lyon", "75012 Paris"))!!
        val stops = JSONObject(json).getJSONArray("stops")
        assertEquals(2, stops.length())
        val charge = stops.getJSONObject(0)
        assertEquals(120_000, charge.getInt("leg_meters"))
        assertEquals(4_200, charge.getInt("leg_seconds"))
        assertEquals(12, charge.getInt("arrival_percent"))
        assertEquals("Aire de test", charge.getString("name"))
        assertEquals("A6, km 100", charge.getString("address"))
        assertFalse(charge.getBoolean("destination"))
        assertEquals(70, charge.getJSONObject("charge").getInt("departure_percent"))
        assertEquals(1_500, charge.getJSONObject("charge").getInt("charge_seconds"))
        assertEquals(150, charge.getJSONObject("charge").getInt("max_power_kw"))
        val end = stops.getJSONObject(1)
        assertTrue(end.getBoolean("destination"))
        assertEquals(20, end.getInt("arrival_percent"))
        assertEquals("Gare de Lyon", end.getString("name"))
        assertFalse(end.has("charge"))
    }

    @Test fun `no names when Maps did not send two lines per stop, no figure Maps left out`() {
        val json = RouteStops.json(forecast(Stop(null, null), Stop(AtDistance(5_000, 9_000, null), null)), capacity, listOf("Only one"))!!
        val stops = JSONObject(json).getJSONArray("stops")
        assertFalse(stops.getJSONObject(0).has("name"))
        assertFalse(stops.getJSONObject(0).has("arrival_percent"))
        assertFalse(stops.getJSONObject(1).has("leg_seconds"))
    }

    @Test fun `nothing without stops or capacity`() {
        assertNull(RouteStops.json(forecast(), capacity, emptyList()))
        assertNull(RouteStops.json(forecast(Stop(AtDistance(1, 1, 1), null)), 0, emptyList()))
    }
}
