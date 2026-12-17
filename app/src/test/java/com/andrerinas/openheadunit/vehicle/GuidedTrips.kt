package com.andrerinas.openheadunit.vehicle

import org.json.JSONObject
import kotlin.math.exp
import kotlin.math.roundToInt

/**
 * Guided trips for the consumption learning's tests, minute by minute: before each minute, Maps
 * forecasts the arrival from the energy it was sent and its own consumption per km; then the car
 * drives the minute and the battery gives its real energy.
 */
internal object GuidedTrips {
    const val CAPACITY_WH = 45_900

    /** One minute at [kmh]: Maps counts [mapsWhPerKm], the battery really gives [realWhPerKm]. */
    class Minute(val kmh: Double, val mapsWhPerKm: Double, val realWhPerKm: Double, val heatW: Float = 0f) {
        val km: Double get() = kmh / 60.0
    }

    fun town(n: Int, maps: Double = 120.0, real: Double = 130.0, heatW: Float = 0f) = List(n) { Minute(30.0, maps, real, heatW) }
    fun road(n: Int, maps: Double = 140.0, real: Double = 150.0) = List(n) { Minute(80.0, maps, real) }
    fun motorway(n: Int, maps: Double = 180.0, real: Double = 190.0) = List(n) { Minute(120.0, maps, real) }

    fun header(): JSONObject = JSONObject().put("version", "Standard 51 kWh").put("capacitySentKwh", CAPACITY_WH / 1000.0)

    /** What Maps was sent, as recorded with each forecast. */
    fun sent(reserveWh: Int, c: Float = 0.45f): TripLog.Sent = TripLog.Sent(reserveWh, 170f, c, 7_000, 10f, 1f)

    /** The same at 20 °C: no cold surcharge in the rolling force. */
    fun warm(s: TripLog.Sent): TripLog.Sent = TripLog.Sent(s.reserveWh, s.a, s.c, s.auxW, 20f, s.live)

    /**
     * [minutes] whose battery gives what the model sent ([sent], at 20 °C: [warm]) gives replayed on
     * them, its rolling part times [rolling], its air part times [air] and the start reserve held
     * back ([reserveWh], released over the first 15 km as [drive] does) times [reserve]: what the
     * other apps' learning, which replays the model on the real driving, is to find.
     */
    fun physical(minutes: List<Minute>, rolling: Double, air: Double, reserve: Double = 1.0, reserveWh: Double = 500.0): List<Minute> {
        val s = sent(0)
        var km = 0.0
        return minutes.map { m ->
            val v = m.kmh / 3.6
            val road = ConsumptionTrip.GOOGLE_ROAD / Mg4MapsEnergyModel.DRIVETRAIN / 3.6
            val rollingWh = s.a!! * m.km * road
            val airWh = s.c!! * v * v * m.km * road
            val electronicsWh = Mg4MapsEnergyModel.ELECTRONICS_W * 60.0 * ConsumptionTrip.GOOGLE_AUX / 3600.0
            val before = reserveWh * (1 - km / 15.0).coerceAtLeast(0.0)
            km += m.km
            val after = reserveWh * (1 - km / 15.0).coerceAtLeast(0.0)
            val wh = rolling * rollingWh + air * airWh + electronicsWh + reserve * (before - after)
            Minute(m.kmh, m.mapsWhPerKm, wh / m.km, m.heatW)
        }
    }

    /**
     * A trip guided by another app ([own]: the minutes it guided), MG4Link forecasting it with the
     * model the other apps' learning's [header] says it applied to the base one (170 N, 0.45 and
     * 500 Wh of start reserve, at 20 °C), its battery giving the base model replayed times
     * [rolling], [air] and [reserve] ([physical]).
     */
    fun ownTrip(
        header: JSONObject?, minutes: List<Minute>, rolling: Double, air: Double, reserve: Double = 1.0,
        own: (Int) -> Boolean = { true },
    ): TripLog {
        val o = header?.optJSONArray("offsets")?.let { a -> DoubleArray(a.length()) { a.getDouble(it) } } ?: ConsumptionLearner.TODAY
        val base = sent(0)
        return drive(physical(minutes, rolling, air, reserve), reserveWh = 500 * exp(o[ConsumptionLearner.RESERVE]), own = own) { _, s ->
            TripLog.Sent(s.reserveWh, (base.a!! * exp(o[ConsumptionLearner.ROLLING])).toFloat(),
                (base.c!! * exp(o[ConsumptionLearner.AIR])).toFloat(), s.auxW, 20f, 1f)
        }.also { t -> header?.let { t.header.put(OwnLearning.HEADER, it) } }
    }

    /**
     * Drives [minutes] guided to where they end, from [startPercent]. The start reserve
     * [reserveWh] is held back from Maps and released over the first 15 km. [extraKm] more of
     * route in Maps' forecasts than the car drives (it stopped short); [gauge] scales the
     * battery's % against the energy it measures; [sentAt] changes what was sent with a forecast;
     * without [power] the car gives no battery power; [own]: MG4Link's own forecasts instead of
     * Maps' (another app guides), for the forecasts it says, the same without the learning [rawShift]
     * Wh higher at arrival.
     */
    fun drive(
        minutes: List<Minute>,
        reserveWh: Double = 500.0,
        startPercent: Double = 80.0,
        extraKm: Double = 0.0,
        gauge: Double = 1.0,
        typed: Int? = null,
        power: Boolean = true,
        own: (Int) -> Boolean = { false },
        rawShift: Int = 0,
        sentAt: (Int, TripLog.Sent) -> TripLog.Sent = { _, s -> s },
    ): TripLog {
        val trip = TripLog(header(), typed, startPercent.toFloat())
        var km = 0.0
        var used = 0.0
        val totalKm = minutes.sumOf { it.km } + extraKm
        for ((i, m) in minutes.withIndex()) {
            val battery = startPercent / 100 * CAPACITY_WH - used * gauge
            val percent = battery / CAPACITY_WH * 100
            val reserve = reserveWh * (1 - km / 15.0).coerceAtLeast(0.0)
            val sentWh = (battery - reserve).roundToInt()
            val mapsLeft = minutes.drop(i).sumOf { it.km * it.mapsWhPerKm } + extraKm * minutes.last().mapsWhPerKm
            val left = totalKm - km
            val arrival = MapsEnergyForecast.AtDistance((left * 1000).roundToInt(), (sentWh - mapsLeft).roundToInt(), (left / m.kmh * 3600).roundToInt())
            val forecast = MapsEnergyForecast.Forecast(nextStop = arrival, toEmpty = null, nextCharging = null,
                stops = listOf(MapsEnergyForecast.Stop(arrival, null)), atMs = i * 60_000L)
            // Another app's time left is the time really left, as a good guess of the traffic would be.
            val appSeconds = (minutes.size - i) * 60L + (extraKm / minutes.last().kmh * 3600).roundToInt()
            if (own(i)) trip.addOwnForecast(percent.toFloat(), sentWh, arrival.meters, appSeconds, arrival.energyWh,
                sentAt(i, sent(reserve.roundToInt())), rawWh = arrival.energyWh + rawShift)
            else trip.addMapsForecast(percent.toFloat(), sentWh, forecast, sentAt(i, sent(reserve.roundToInt())))
            km += m.km
            used += m.km * m.realWhPerKm
            val after = (startPercent / 100 * CAPACITY_WH - used * gauge) / CAPACITY_WH * 100
            trip.tick(60f, m.kmh.toFloat(), if (power) (m.realWhPerKm * m.kmh).toFloat() else 0f, after.toFloat(), 10f, true, null, heatW = m.heatW)
        }
        // Parked at the end.
        trip.tick(60f, 0f, 0f, trip.arrivalPercent, 10f, true, null)
        return trip
    }
}
