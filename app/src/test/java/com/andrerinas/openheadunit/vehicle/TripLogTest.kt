package com.andrerinas.openheadunit.vehicle

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [33])
class TripLogTest {

    private fun trip() = TripLog(JSONObject().put("version", "Standard 51 kWh"), 42, 80f)

    @Test
    fun `energy, regeneration and distance add up`() {
        val t = trip()
        t.tick(3600f, 100f, 10_000f, 70f, 10f, false, null)
        t.tick(360f, 50f, -5_000f, 69f, 10f, false, null)
        val s = t.segments.single()
        assertEquals(105f, s.km, 0.01f)
        assertEquals(10f, s.outKwh, 0.01f)
        assertEquals(0.5f, s.regenKwh, 0.01f)
    }

    @Test
    fun `a climate or temperature change starts a segment`() {
        val t = trip()
        t.tick(1f, 50f, 1000f, 70f, 10f, false, null)
        t.tick(1f, 50f, 1000f, 70f, 10.5f, false, null)
        assertEquals(1, t.segments.size)
        t.tick(1f, 50f, 1000f, 70f, 10.5f, true, null)
        assertEquals(2, t.segments.size)
        t.tick(1f, 50f, 1000f, 70f, 12f, true, null)
        assertEquals(3, t.segments.size)
    }

    @Test
    fun `arrival is the charge when the car last moved`() {
        val t = trip()
        t.tick(1f, 50f, 1000f, 70f, 10f, false, null)
        t.tick(100f, 0f, 500f, 69f, 10f, false, null)
        assertEquals(70f, t.arrivalPercent, 0.01f)
        assertEquals(100f, t.stoppedFor, 0.01f)
    }

    @Test
    fun `a trip long enough or with a real drop is representative`() {
        val good = trip().apply { tick(3600f, 20f, 1000f, 72f, 10f, false, null) }
        assertEquals(true, good.isRepresentative)
        // 10 km or 8 % is enough, either one.
        val shortBigDrop = trip().apply { tick(700f, 20f, 1000f, 60f, 10f, false, null) }
        assertEquals(true, shortBigDrop.isRepresentative)
        val longSmallDrop = trip().apply { tick(3600f, 50f, 1000f, 77f, 10f, false, null) }
        assertEquals(true, longSmallDrop.isRepresentative)
        val neither = trip().apply { tick(700f, 20f, 1000f, 77f, 10f, false, null) }
        assertEquals(false, neither.isRepresentative)
    }

    @Test
    fun `speeds fall into their buckets`() {
        assertEquals(0, TripLog.bucketOf(10f))
        assertEquals(1, TripLog.bucketOf(30f))
        assertEquals(6, TripLog.bucketOf(140f))
    }

    @Test
    fun `a saved trip comes back unchanged`() {
        val t = trip()
        t.tick(10f, 90f, 20_000f, 70f, 10f, true, TripLog.Model(200f, 0.39f, 900) { 15_000f })
        val back = TripLog.fromJson(JSONObject(t.toJson().toString()))
        assertEquals(42, back.mapsArrivalPercent)
        assertEquals(80f, back.startPercent, 0.01f)
        val s = back.segments.single()
        assertEquals(t.segments.single().outKwh, s.outKwh, 0.001f)
        assertEquals(900, s.modelAuxW)
        assertEquals(10f, s.speedSeconds[4], 0.01f)
        assertEquals("Standard 51 kWh", back.header.getString("version"))
    }

    @Test
    fun `climb speeding up and the pack resistance are kept`() {
        val t = trip()
        // 0 to 36 km/h: 1/2 v^2 = 50 J/kg = 13.9 Wh per tonne.
        t.tick(1f, 0f, 1000f, 80f, 10f, false, null, 350f, 10f, TripLog.Extras(altitudeM = 100.0))
        t.tick(1f, 36f, 30_000f, 80f, 10f, false, null, 340f, 90f, TripLog.Extras(altitudeM = 101.0))
        t.tick(1f, 36f, 20_000f, 80f, 10f, false, null, 344f, 60f, TripLog.Extras(altitudeM = 110.0))
        for (k in 0 until 40) t.tick(1f, 36f, 10_000f, 80f, 10f, false, null, 350f - (k % 4) * 3f, 10f + (k % 4) * 30f, TripLog.Extras(altitudeM = 104.0))
        val seg = t.toJson().getJSONArray("segments").getJSONObject(0)
        assertEquals(13.9, seg.getDouble("accelWhPerT"), 0.1)
        assertEquals(10.0, seg.getDouble("climbM"), 0.01)
        assertEquals(6.0, seg.getDouble("descentM"), 0.01)
        assertEquals(0.1, seg.getDouble("packOhm"), 0.02)
    }

    @Test
    fun `the exported file is schema 4 and keeps the header`() {
        val header = JSONObject().put("version", "Standard 51 kWh").put("netSource", "CAR").put("sohSource", "MEASURED")
            .put("measuredKwh", 58.5).put("precisePercent", true).put("modelRolling", 0.0097)
            .put("tireKpa", org.json.JSONArray().put(250.0).put(250.0).put(JSONObject.NULL).put(240.0))
        val t = TripLog(header, 42, 80f)
        t.tick(10f, 50f, 8_000f, 79f, 10f, false, null)
        val json = t.toJson()
        assertEquals(4, json.getInt("schema"))
        assertEquals("CAR", json.getString("netSource"))
        assertEquals("MEASURED", json.getString("sohSource"))
        assertEquals(58.5, json.getDouble("measuredKwh"), 0.001)
        assertEquals(true, json.getBoolean("precisePercent"))
        assertEquals(4, json.getJSONArray("tireKpa").length())
        // And back, after the app restarted in the middle of a trip.
        val back = TripLog.fromJson(JSONObject(json.toString())).toJson()
        assertEquals(4, back.getInt("schema"))
        assertEquals("CAR", back.getString("netSource"))
        assertEquals(0.0097, back.getDouble("modelRolling"), 0.00001)
    }

    @Test
    fun `the drive mode is kept for each segment`() {
        val t = trip()
        t.tick(10f, 50f, 8_000f, 79f, 10f, false, null, extras = TripLog.Extras(driveMode = 4))
        t.tick(10f, 50f, 8_000f, 79f, 10f, false, null, extras = TripLog.Extras(driveMode = 2))
        val seg = TripLog.fromJson(JSONObject(t.toJson().toString())).toJson().getJSONArray("segments").getJSONObject(0)
        assertEquals(2, seg.getInt("driveMode"))
    }

    @Test
    fun `Maps' forecasts during the trip are kept and come back from the saved file`() {
        val t = trip()
        t.tick(600f, 60f, 3_000f, 79f, 10f, false, null)
        val f = MapsEnergyForecast.Forecast(
            nextStop = MapsEnergyForecast.AtDistance(19_599, 9_306, 1_490), toEmpty = null, nextCharging = null,
            stops = listOf(
                MapsEnergyForecast.Stop(MapsEnergyForecast.AtDistance(19_599, 9_306, 1_490), MapsEnergyForecast.Charging(37_442, 350_000, 2_167)),
                MapsEnergyForecast.Stop(MapsEnergyForecast.AtDistance(66_276, 14_269, 4_685), null)),
            atMs = 0)
        t.addMapsForecast(78.5f, 12_055, f, TripLog.Sent(500, 170.04f, 0.45123f, 7_000, 10f, 1.05f))
        t.addMapsForecast(null, null, f)
        val back = TripLog.fromJson(JSONObject(t.toJson().toString()))
        assertEquals(2, back.mapsForecasts.size)
        assertEquals(listOf(600.0, 10.0, 78.5, 12_055.0, 19.6, 9_306.0, 85.9, 14_269.0, 1.0), back.mapsForecasts[0].take(TripLog.BASE_FIELDS))
        // For the consumption learning: the battery's net energy, v² x km, time moving, then what Maps had been sent.
        assertEquals(TripLog.FORECAST_FIELDS.size, back.mapsForecasts[0].size)
        assertEquals(listOf(500.0, 2_777.8, 600.0, 0.0, 0.0, 500.0, 170.0, 0.4512, 7_000.0, 10.0, 1_490.0, 1.05, 0.0, -1.0),
            back.mapsForecasts[0].drop(TripLog.BASE_FIELDS))
        assertEquals(-1.0, back.mapsForecasts[1][2], 0.0)
        assertEquals(-1.0, back.mapsForecasts[1][3], 0.0)
        // Nothing sent known: no model, no temperature.
        assertEquals(-1.0, back.mapsForecasts[1][TripLog.F_A], 0.0)
        assertEquals(TripLog.NO_TEMP, back.mapsForecasts[1][TripLog.F_TEMP], 0.0)
        val json = back.toJson()
        assertEquals(TripLog.FORECAST_FIELDS.size, json.getJSONArray("mapsForecastFields").length())
        assertEquals(false, back.header.has("mapsForecasts"))
        // The driver's typed figure stays the trip's forecast.
        assertEquals(42, back.mapsArrivalPercent)
        // None sent: no list in the file.
        assertEquals(false, trip().toJson().has("mapsForecasts"))
    }

    @Test
    fun `MG4Link's own forecasts are kept apart from Maps' and never taken for them`() {
        val t = autoTrip()
        t.tick(600f, 60f, 3_000f, 79f, 10f, false, null)
        t.addOwnForecast(78.5f, 12_055, 19_599, 1_490, 9_306, TripLog.Sent(500, 170.04f, 0.45123f, 7_000, 10f, 1f), rawWh = 9_650)
        val back = TripLog.fromJson(JSONObject(t.toJson().toString()))
        val row = back.mapsForecasts.single()
        assertEquals(true, back.isOwn(row))
        // The next stop is where it ends: the same distance and energy at both.
        assertEquals(listOf(600.0, 10.0, 78.5, 12_055.0, 19.6, 9_306.0, 19.6, 9_306.0, 0.0), row.take(TripLog.BASE_FIELDS))
        assertEquals(1_490.0, row[TripLog.F_NEXT_S], 0.0)
        // And the same without the other apps' learning.
        assertEquals(9_650.0, row[TripLog.F_RAW_WH], 0.0)
        // Not Maps' forecast: the trip has none, for the trips shared and the arrival figure.
        assertNull(back.mapsArrival())
        assertEquals("no Maps forecast", back.rejection())
        // A row from before the field: Maps'.
        assertEquals(false, back.isOwn(row.copyOf(TripLog.F_OWN)))
    }

    private fun autoTrip() = TripLog(JSONObject().put("version", "Standard 51 kWh").put("capacitySentKwh", 45.664), null, 80f)

    /** Maps' forecast for a next stop [nextKm] away, then the destination [destKm] away (the same when equal). */
    private fun forecast(nextKm: Int, nextWh: Int, destKm: Int = nextKm, destWh: Int = nextWh, chargeFirst: Boolean = false) =
        MapsEnergyForecast.Forecast(
            nextStop = MapsEnergyForecast.AtDistance(nextKm * 1000, nextWh, null), toEmpty = null, nextCharging = null,
            stops = if (destKm == nextKm) listOf(MapsEnergyForecast.Stop(MapsEnergyForecast.AtDistance(nextKm * 1000, nextWh, null), null))
            else listOf(
                MapsEnergyForecast.Stop(MapsEnergyForecast.AtDistance(nextKm * 1000, nextWh, null),
                    if (chargeFirst) MapsEnergyForecast.Charging(40_000, 350_000, 1_800) else null),
                MapsEnergyForecast.Stop(MapsEnergyForecast.AtDistance((destKm - nextKm) * 1000, destWh, null), null)),
            atMs = 0)

    /** Drives [km] at 100 km/h down to [percent], then waits parked. */
    private fun TripLog.drive(km: Int, percent: Float) {
        tick(km * 36f, 100f, 15_000f, percent, 10f, false, null)
        tick(300f, 0f, 500f, percent, 10f, false, null)
    }

    @Test
    fun `a trip recorded by itself is kept when Maps forecast where it ended`() {
        val t = autoTrip()
        assertEquals("no Maps forecast", t.rejection())
        t.addMapsForecast(80f, 30_000, forecast(50, 21_000))
        t.drive(50, 60f)
        assertEquals(null, t.rejection())
        val m = t.mapsArrival()!!
        assertEquals(0f, m.atKm, 0.01f)
        assertEquals(80f, m.atPercent!!, 0.01f)
        assertEquals(21_000, m.energyWh)
        // 21 kWh of the 45.664 sent: what Maps showed.
        assertEquals(46, t.mapsArrivalPercent)
        // Back from the file: worked out again, never taken for a typed figure.
        val back = TripLog.fromJson(JSONObject(t.toJson().toString()))
        assertEquals(null, back.typedForecast)
        assertEquals("maps", t.toJson().getString("mapsArrivalSource"))
        assertEquals(46, back.mapsArrivalPercent)
    }

    @Test
    fun `the destination counts only with no charge before it`() {
        val t = autoTrip()
        t.addMapsForecast(80f, 30_000, forecast(30, 25_000, destKm = 50, destWh = 21_000))
        t.drive(50, 60f)
        assertEquals(21_000, t.mapsArrival()!!.energyWh)
        val c = autoTrip()
        c.addMapsForecast(80f, 30_000, forecast(30, 25_000, destKm = 50, destWh = 35_000, chargeFirst = true))
        c.drive(50, 60f)
        assertEquals("no Maps forecast for where it ended", c.rejection())
    }

    @Test
    fun `a trip ended elsewhere, or covered too little after Maps' forecast, is not kept`() {
        val early = autoTrip()
        early.addMapsForecast(80f, 30_000, forecast(80, 15_000))
        early.drive(50, 60f)
        assertEquals("no Maps forecast for where it ended", early.rejection())
        // Within 2 km or 5 % of the stop is the stop.
        val near = autoTrip()
        near.addMapsForecast(80f, 30_000, forecast(52, 21_000))
        near.drive(50, 60f)
        assertEquals(null, near.rejection())
        // Guidance started 45 km in: 5 km and 2 % left to check, neither enough.
        val late = autoTrip()
        late.tick(45 * 36f, 100f, 15_000f, 62f, 10f, false, null)
        late.addMapsForecast(62f, 22_000, forecast(5, 21_000))
        late.tick(5 * 36f, 100f, 15_000f, 60f, 10f, false, null)
        assertEquals("too short", late.rejection())
        // 50 km but 4 % used from the forecast on: 10 km or 8 % is enough, either one.
        val flat = autoTrip()
        flat.addMapsForecast(64f, 30_000, forecast(50, 21_000))
        flat.drive(50, 60f)
        assertEquals(null, flat.rejection())
        // The earliest forecast for the place is the one checked.
        val two = autoTrip()
        two.addMapsForecast(80f, 30_000, forecast(50, 21_000))
        two.tick(20 * 36f, 100f, 15_000f, 72f, 10f, false, null)
        two.addMapsForecast(72f, 26_000, forecast(30, 20_000))
        two.drive(30, 60f)
        assertEquals(0f, two.mapsArrival()!!.atKm, 0.01f)
        assertEquals(21_000, two.mapsArrival()!!.energyWh)
    }
}
