package com.andrerinas.openheadunit.vehicle

import com.andrerinas.openheadunit.aap.protocol.proto.NavigationStatus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MapsEnergyForecastTest {
    /** A forecast Maps sent on 12 Dec 2026 (car parked, a route with two charges): its payload. */
    private val real = hex(
        "0a650a0a088f990110da4820d20b120708acba0320b3151801220808c2a40210b0ae152a190a0a088f990110da4820d50b" +
            "120b08c2a40210b0ae1518f7102a190a0a089acb0710d92e20a830120b0882ef011080b51818d40c2a0c0a0a08e4850410bd6f20cd24")

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    private fun parse(bytes: ByteArray) = NavigationStatus.VehicleEnergyForecast.parseFrom(bytes)

    @After fun reset() = MapsEnergyForecast.clear()

    @Test fun `Maps' message is read field by field`() {
        val f = MapsEnergyForecast.from(parse(real), 1_000)!!
        assertEquals(MapsEnergyForecast.AtDistance(19_599, 9_306, 1_490), f.nextStop)
        // The range: Maps leaves the energy of 0 out.
        assertEquals(MapsEnergyForecast.AtDistance(56_620, 0, 2_739), f.toEmpty)
        assertEquals(MapsEnergyForecast.Charging(37_442, 350_000, null), f.nextCharging)
        assertEquals(3, f.stops.size)
        assertEquals(MapsEnergyForecast.Charging(37_442, 350_000, 2_167), f.stops[0].charging)
        assertEquals(MapsEnergyForecast.AtDistance(124_314, 5_977, 6_184), f.stops[1].arrival)
        assertEquals(MapsEnergyForecast.Charging(30_594, 400_000, 1_620), f.stops[1].charging)
        assertNull(f.stops[2].charging)
        assertTrue(f.chargeAtNextStop)
        assertFalse(f.nextStopIsDestination)
        assertEquals(2, f.chargingStops)
        assertEquals(14_269, f.destinationWh)
        assertEquals(19_599 + 124_314 + 66_276, f.totalMeters)
    }

    @Test fun `percents are over the capacity sent to Maps`() {
        val f = MapsEnergyForecast.from(parse(real), 1_000)!!
        assertEquals(20, MapsEnergyForecast.percent(f.nextStop!!.energyWh, 45_664))
        assertEquals(31, MapsEnergyForecast.percent(f.destinationWh!!, 45_664))
        assertNull(MapsEnergyForecast.percent(1_000, 0))
        assertEquals(100, MapsEnergyForecast.percent(60_000, 45_664))
    }

    @Test fun `an empty forecast, sent while Maps works one out, leaves the last one`() {
        assertNull(MapsEnergyForecast.onMessage(parse(hex("0a00")), 500))
        MapsEnergyForecast.onMessage(parse(real), 1_000)
        assertEquals(1_000, MapsEnergyForecast.onMessage(parse(hex("0a00")), 3_000)!!.atMs)
        assertEquals(1_000, MapsEnergyForecast.current(3_000)!!.atMs)
        assertNull(MapsEnergyForecast.from(parse(hex("0a00")), 0))
        assertNull(MapsEnergyForecast.from(parse(ByteArray(0)), 0))
    }

    @Test fun `a forecast of another quality, an old one sent again, is passed over`() {
        MapsEnergyForecast.onMessage(parse(real), 1_000)
        val stale = NavigationStatus.VehicleEnergyForecast.newBuilder(parse(real)).apply {
            forecastBuilder.setForecastQuality(2).energyAtNextStopBuilder.setArrivalBatteryEnergyWh(5_000)
        }.build()
        assertEquals(9_306, MapsEnergyForecast.onMessage(stale, 2_000)!!.nextStop!!.energyWh)
        assertEquals(1_000, MapsEnergyForecast.current(2_000)!!.atMs)
    }

    @Test fun `a forecast is kept two and a half minutes, Maps sending one a minute`() {
        MapsEnergyForecast.onMessage(parse(real), 1_000)
        assertTrue(MapsEnergyForecast.current(1_000 + MapsEnergyForecast.FRESH_MS) != null)
        assertNull(MapsEnergyForecast.current(1_001 + MapsEnergyForecast.FRESH_MS))
        MapsEnergyForecast.onMessage(parse(real), 1_000)
        MapsEnergyForecast.clear()
        assertNull(MapsEnergyForecast.current(1_000))
    }

    @Test fun `an arrival without energy is no forecast, not an empty battery`() {
        val atStop = NavigationStatus.EnergyAtDistance.newBuilder().setDistanceMeters(12_000).setTimeToArrivalSeconds(600)
        val message = NavigationStatus.VehicleEnergyForecast.newBuilder().setForecast(
            NavigationStatus.EnergyForecast.newBuilder().setEnergyAtNextStop(atStop).setForecastQuality(1)
        ).build()
        val forecast = MapsEnergyForecast.from(message, 0L)!!
        assertNull(forecast.nextStop)
    }

    @Test fun `the log line holds figures only`() {
        val f = MapsEnergyForecast.from(parse(real), 1_000)!!
        assertEquals("next stop 19 km, 20 % (charge), destination 210 km, 31 %, range 56 km, 2 charge(s): " +
            "to 82 % at 350 kW in 36 min, to 67 % at 400 kW in 27 min", MapsEnergyForecast.summary(f, 45_664))
    }
}
