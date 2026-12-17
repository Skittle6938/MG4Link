package com.andrerinas.openheadunit.vehicle

import com.andrerinas.openheadunit.vehicle.ConsumptionLearner.Measurement
import com.andrerinas.openheadunit.vehicle.TripLog.Companion.F_A
import com.andrerinas.openheadunit.vehicle.TripLog.Companion.F_AUX_W
import com.andrerinas.openheadunit.vehicle.TripLog.Companion.F_C
import com.andrerinas.openheadunit.vehicle.TripLog.Companion.F_CHARGES
import com.andrerinas.openheadunit.vehicle.TripLog.Companion.F_COOL_WS
import com.andrerinas.openheadunit.vehicle.TripLog.Companion.F_DEST_KM
import com.andrerinas.openheadunit.vehicle.TripLog.Companion.F_DEST_WH
import com.andrerinas.openheadunit.vehicle.TripLog.Companion.F_HEAT_WS
import com.andrerinas.openheadunit.vehicle.TripLog.Companion.F_KM
import com.andrerinas.openheadunit.vehicle.TripLog.Companion.F_MOVING_S
import com.andrerinas.openheadunit.vehicle.TripLog.Companion.F_NET_WH
import com.andrerinas.openheadunit.vehicle.TripLog.Companion.F_NEXT_KM
import com.andrerinas.openheadunit.vehicle.TripLog.Companion.F_NEXT_S
import com.andrerinas.openheadunit.vehicle.TripLog.Companion.F_NEXT_WH
import com.andrerinas.openheadunit.vehicle.TripLog.Companion.F_PERCENT
import com.andrerinas.openheadunit.vehicle.TripLog.Companion.F_RESERVE_WH
import com.andrerinas.openheadunit.vehicle.TripLog.Companion.F_S
import com.andrerinas.openheadunit.vehicle.TripLog.Companion.F_SENT_WH
import com.andrerinas.openheadunit.vehicle.TripLog.Companion.F_TEMP
import com.andrerinas.openheadunit.vehicle.TripLog.Companion.F_V2_KM
import kotlin.math.abs
import kotlin.math.exp

/**
 * What one recorded trip tells the consumption learning (study of 13 Dec 2026, A.4): Maps' forecast
 * of the energy to the place the trip ended against the energy the battery really gave, for the
 * whole trip, and for each speed band (town, road, motorway) the stretches between two forecasts of
 * Maps add up to. MG4Link's own model only splits each forecast into its six parts. The other
 * apps' learning ([OwnLearning]) measures MG4Link's own forecasts the same way, recorded while
 * another app guided (#114); it only reads the whole trip.
 */
object ConsumptionTrip {

    /** Why a trip teaches nothing; NO_POWER: the car gave no battery power to check its % with. */
    enum class Skip { NO_FORECAST, ELSEWHERE, SHORT, TEST_VALUES, GAUGE, NO_POWER }

    /**
     * The trip as seen by the learning: its [measurements] (the speed bands, or the whole trip),
     * the [whole] trip's own figures for the journal (the forecast at the start against the
     * battery), or why it was left out ([skip]).
     */
    class Result(
        val measurements: List<Measurement>,
        val whole: Measurement?,
        val skip: Skip?,
        val km: Double,
        /** Share of the distance at 90 km/h or more. */
        val fastShare: Double,
        val tempC: Double?,
        val heated: Boolean,
        val cooled: Boolean,
        /** MG4Link's own forecasts: the energy the start's forecast gave without the learning (Wh). */
        val rawPredictedWh: Double? = null,
        /** MG4Link's own forecasts: the speed mix measured per band of the app's average speed ([mixOf]). */
        val mix: DoubleArray? = null,
    )

    /** Town below this average speed between two forecasts, motorway from [MOTORWAY_KMH]. */
    const val ROAD_KMH = 60.0
    const val MOTORWAY_KMH = 100.0

    /** A band counts once Maps and the battery each put this much energy in it. */
    const val MIN_BAND_WH = 600.0

    /** At least this many bands, else the whole trip is one measurement. */
    const val MIN_BANDS = 2

    /** The battery's own measurement and its % may differ this much; beyond, the gauge jumped. */
    const val GAUGE_TOLERANCE = 0.10

    /** Below this much measured energy, the gauge can't be checked and the bands can't be split. */
    private const val MIN_MEASURED_WH = 300.0

    /** Two forecasts further apart than this are not one stretch (guidance stopped, a long wait). */
    const val MAX_STRETCH_S = 300.0

    /** A new route: the distance left to the end moved this much more than the car drove. */
    const val ROUTE_JUMP_KM = 1.0

    /**
     * Where the trip ended against where Maps' last forecast put the end: this far, plus this
     * share of the distance left then (the car's distance is read from its speed, a few % off).
     */
    const val END_KM = 1.0
    const val END_SHARE = 0.05

    /** The speed mix is measured over this much of the trip left at least, km. */
    const val MIX_MIN_KM = 10.0

    /** Maps' own losses on the road load and on the auxiliaries (bench of 12 Dec 2026). */
    const val GOOGLE_ROAD = 1.08
    const val GOOGLE_AUX = 1.02

    /**
     * The measurements of [trip], made with what was sent against the base model ([offsets], log
     * per part: ConsumptionLearner.offsets or TODAY) on a battery of [capacityWh] as sent to Maps.
     *
     * [own]: from MG4Link's own forecasts, made while another app guided (the other apps' learning,
     * #114). Its forecasts, worked out at the average speed left, can't be compared stretch by
     * stretch: each stretch compares instead the model as it was, replayed on how the car was
     * really driven, with the battery. The forecast at the start is still the journal's [Result.whole].
     */
    fun measure(trip: TripLog, offsets: DoubleArray, capacityWh: Int, testValues: Boolean = false, own: Boolean = false): Result {
        val endKm = trip.totalKm.toDouble()
        val rows = trip.mapsForecasts.filter { it.size > TripLog.F_LIVE && trip.isOwn(it) == own }
        var raw: Double? = null
        var mix: DoubleArray? = null
        fun result(skip: Skip?, measurements: List<Measurement> = emptyList(), whole: Measurement? = null, start: DoubleArray? = null): Result {
            val km = endKm - (start?.get(F_KM) ?: 0.0)
            val fast = trip.segments.sumOf { s -> (TripLog.bucketOf(90f) until s.speedKm.size).sumOf { s.speedKm[it].toDouble() } }
            val all = trip.segments.sumOf { it.km.toDouble() }
            val temp = start?.get(F_TEMP)?.takeIf { it != TripLog.NO_TEMP }
            val heated = start != null && trip.totals.heatWs - start[F_HEAT_WS] > 0
            val cooled = start != null && trip.totals.coolWs - start[F_COOL_WS] > 0
            return Result(measurements, whole, skip, km, if (all > 0) fast / all else 0.0, temp, heated, cooled, raw, mix)
        }
        if (rows.isEmpty() || trip.typedForecast != null || capacityWh <= 0) return result(Skip.NO_FORECAST)
        if (testValues) return result(Skip.TEST_VALUES)
        val coarse = maxOf(2.0, endKm * 0.05)
        // The energy Maps forecast left at the place the trip ended, and how far that was.
        fun target(f: DoubleArray): Pair<Double, Double>? {
            val at = f[F_KM]
            if (f[F_NEXT_WH] >= 0 && f[F_NEXT_KM] >= 0 && abs(at + f[F_NEXT_KM] - endKm) <= coarse) return f[F_NEXT_WH] to f[F_NEXT_KM]
            if (f[F_DEST_WH] >= 0 && f[F_CHARGES] == 0.0 && f[F_DEST_KM] >= 0 && abs(at + f[F_DEST_KM] - endKm) <= coarse)
                return f[F_DEST_WH] to f[F_DEST_KM]
            return null
        }
        // The battery's real energy as Maps was last sent it: what it got plus the start reserve held back.
        fun energy(f: DoubleArray): Double? =
            if (f[F_SENT_WH] >= 0 && f[F_RESERVE_WH] >= 0) f[F_SENT_WH] + f[F_RESERVE_WH] else null
        fun sent(f: DoubleArray) = f[F_A] > 0 && f[F_C] > 0
        val last = rows.lastOrNull { target(it) != null } ?: return result(Skip.ELSEWHERE)
        val lastLeft = target(last)!!.second
        // The trip ended where Maps' last forecast put the end: not a stop short of it, nor past it.
        val endAt = last[F_KM] + lastLeft
        if (abs(endKm - endAt) > END_KM + END_SHARE * lastLeft) return result(Skip.ELSEWHERE)
        val start = rows.firstOrNull { f ->
            val t = target(f)
            t != null && f[F_PERCENT] >= 0 && energy(f) != null && sent(f) &&
                abs(f[F_KM] + t.second - endAt) <= END_KM + END_SHARE * t.second
        } ?: return result(Skip.ELSEWHERE)
        val first = rows.indexOf(start)
        // Enough to learn from: the distance or the battery used, either one (the owner's choice, 14 Dec).
        if (endKm - start[F_KM] < TripLog.MIN_KM && start[F_PERCENT] - trip.arrivalPercent < TripLog.MIN_DROP_PERCENT)
            return result(Skip.SHORT, start = start)
        val predicted = energy(start)!! - target(start)!!.first
        val realWhole = (start[F_PERCENT] - trip.arrivalPercent) / 100.0 * capacityWh
        val t = trip.totals
        // From the start on, the whole of the start reserve was to be used by the end.
        val wholeParts = parts(start, endKm - start[F_KM], t.v2Km - start[F_V2_KM], t.movingS - start[F_MOVING_S],
            t.heatWs - start[F_HEAT_WS], t.coolWs - start[F_COOL_WS], start[F_RESERVE_WH], offsets)
        val whole = Measurement(predicted, realWhole, shares(wholeParts))
        if (predicted <= 0) return result(Skip.ELSEWHERE, start = start)
        if (own) {
            raw = start.getOrNull(TripLog.F_RAW_WH)?.takeIf { it >= 0 }?.let { energy(start)!! - it }
            mix = mixOf(rows, first, endKm, t.v2Km) { target(it)?.second }
        }
        // The battery's own measurement against its %: a jump of the gauge (LFP) teaches nothing.
        val measured = t.netAtMoveWh - start[F_NET_WH]
        // A trip this long that the power hardly moved: the power was not read, the gauge did not jump.
        if (measured < MIN_MEASURED_WH) return result(Skip.NO_POWER, whole = whole, start = start)
        val scale = realWhole / measured
        if (abs(scale - 1) > GAUGE_TOLERANCE) return result(Skip.GAUGE, whole = whole, start = start)

        // The stretches between two forecasts, put in their speed band.
        val bandPredicted = DoubleArray(3)
        val bandReal = DoubleArray(3)
        val bandParts = Array(3) { DoubleArray(PARTS) }
        for (i in first until rows.size - 1) {
            val a = rows[i]
            val b = rows[i + 1]
            if (own) {
                // The model as it was at the stretch's start, on what the car did over it.
                val seconds = b[F_S] - a[F_S]
                val km = b[F_KM] - a[F_KM]
                if (!sent(a) || seconds <= 0 || seconds > MAX_STRETCH_S || km <= 0) continue
                val band = band(km / (seconds / 3600.0))
                val p = parts(a, km, b[F_V2_KM] - a[F_V2_KM], b[F_MOVING_S] - a[F_MOVING_S], b[F_HEAT_WS] - a[F_HEAT_WS],
                    b[F_COOL_WS] - a[F_COOL_WS], (a[F_RESERVE_WH] - b[F_RESERVE_WH]).coerceAtLeast(0.0), offsets, replay = true)
                bandPredicted[band] += replayed(p)
                bandReal[band] += (b[F_NET_WH] - a[F_NET_WH]) * scale
                for (k in 0 until PARTS) bandParts[band][k] += p[k]
                continue
            }
            val ta = target(a) ?: continue
            val tb = target(b) ?: continue
            val ea = energy(a) ?: continue
            val eb = energy(b) ?: continue
            if (!sent(a) || !sent(b)) continue
            val seconds = b[F_S] - a[F_S]
            val km = b[F_KM] - a[F_KM]
            if (seconds <= 0 || seconds > MAX_STRETCH_S || km <= 0) continue
            // The same model sent at both ends: a change cuts the stretch.
            if (abs(a[F_A] - b[F_A]) > 0.05 || abs(a[F_C] - b[F_C]) > 0.00005 || a[F_AUX_W] != b[F_AUX_W] || a[F_TEMP] != b[F_TEMP]) continue
            // The same route: the distance left fell by what the car drove.
            if (abs(ta.second - km - tb.second) > ROUTE_JUMP_KM) continue
            val band = band(km / (seconds / 3600.0))
            bandPredicted[band] += (ea - ta.first) - (eb - tb.first)
            bandReal[band] += (b[F_NET_WH] - a[F_NET_WH]) * scale
            val p = parts(a, km, b[F_V2_KM] - a[F_V2_KM], b[F_MOVING_S] - a[F_MOVING_S], b[F_HEAT_WS] - a[F_HEAT_WS],
                b[F_COOL_WS] - a[F_COOL_WS], (a[F_RESERVE_WH] - b[F_RESERVE_WH]).coerceAtLeast(0.0), offsets)
            for (k in 0 until PARTS) bandParts[band][k] += p[k]
        }
        val bands = (0 until 3).filter { bandPredicted[it] >= MIN_BAND_WH && bandReal[it] >= MIN_BAND_WH }
            .map { Measurement(bandPredicted[it], bandReal[it], shares(bandParts[it]), it) }
        // MG4Link's own: the whole trip replayed too, its own forecast only for the journal.
        val fallback = if (own) {
            val replay = parts(start, endKm - start[F_KM], t.v2Km - start[F_V2_KM], t.movingS - start[F_MOVING_S],
                t.heatWs - start[F_HEAT_WS], t.coolWs - start[F_COOL_WS], start[F_RESERVE_WH], offsets, replay = true)
            Measurement(replayed(replay), realWhole, shares(replay))
        } else whole
        val measurements = if (bands.size >= MIN_BANDS) bands else listOf(fallback)
        return result(null, measurements, whole, start)
    }

    /** The energy of the model replayed: its parts, the cold one being already in the rolling one. */
    private fun replayed(parts: DoubleArray): Double = parts.indices.filter { it != ConsumptionLearner.COLD }.sumOf { parts[it] }

    /**
     * The speed mix of a trip MG4Link forecast itself: from forecasts that knew its end, the first
     * in each band of the app's average speed to the end ([band]) with [MIX_MIN_KM] still to go, the
     * mean square speed the car then drove to the end ([endV2Km]: the trip's sum of v² × km) against
     * that average speed squared. NaN for a band no forecast measured.
     */
    internal fun mixOf(rows: List<DoubleArray>, first: Int, endKm: Double, endV2Km: Double, leftKm: (DoubleArray) -> Double?): DoubleArray {
        val out = DoubleArray(3) { Double.NaN }
        for (i in first until rows.size) {
            val f = rows[i]
            val forecastKm = leftKm(f) ?: continue
            val left = endKm - f[F_KM]
            val seconds = f[F_NEXT_S]
            if (left < MIX_MIN_KM || forecastKm <= 0 || seconds <= 0) continue
            val average = forecastKm * 1000 / seconds
            val b = band(average * 3.6)
            if (!out[b].isNaN()) continue
            val m = (endV2Km - f[F_V2_KM]) / left / (average * average)
            if (m.isFinite() && m > 0) out[b] = m
        }
        return out
    }

    fun band(kmh: Double): Int = when {
        kmh < ROAD_KMH -> 0
        kmh < MOTORWAY_KMH -> 1
        else -> 2
    }

    /** The six learned parts and the electronics, in that order. */
    private const val PARTS = 7

    /**
     * How Maps' forecast over a stretch splits (Wh): rolling (cold included), cold, air, heating,
     * A/C, start reserve, then the electronics, with the model sent at the stretch's start ([f]) and
     * what that model held against the base ([offsets]). [replay]: the model on what the car really
     * did, without the live pace correction, which only foresees the driver's speeds.
     */
    internal fun parts(
        f: DoubleArray, km: Double, v2Km: Double, movingS: Double, heatWs: Double, coolWs: Double, reserveWh: Double,
        offsets: DoubleArray, replay: Boolean = false,
    ): DoubleArray {
        val temp = f[F_TEMP].takeIf { it != TripLog.NO_TEMP }?.toFloat() ?: 20f
        val rolling = f[F_A] / Mg4MapsEnergyModel.DRIVETRAIN * km * GOOGLE_ROAD / 3.6
        // The cold correction only scales the cold surcharge's share of the rolling force.
        val surcharge = 1.0 / Mg4MapsEnergyModel.coldFactor(temp) - 1.0
        val cold = exp(offsets[ConsumptionLearner.COLD]) * surcharge
        val coldPart = rolling * cold / (1.0 + cold)
        val live = if (replay) f[TripLog.F_LIVE].takeIf { it > 0 } ?: 1.0 else 1.0
        val air = f[F_C] / live / Mg4MapsEnergyModel.DRIVETRAIN * v2Km * GOOGLE_ROAD / 3.6
        val heat = heatWs * exp(offsets[ConsumptionLearner.HEAT]) * GOOGLE_AUX / 3600.0
        val cool = coolWs * exp(offsets[ConsumptionLearner.COOL]) * GOOGLE_AUX / 3600.0
        val electronics = Mg4MapsEnergyModel.ELECTRONICS_W * movingS * GOOGLE_AUX / 3600.0
        return doubleArrayOf(rolling, coldPart, air, heat, cool, reserveWh, electronics)
            .map { if (it.isFinite()) it.coerceAtLeast(0.0) else 0.0 }.toDoubleArray()
    }

    /** Each learned part's share of the whole forecast; the cold part is already in the rolling one. */
    internal fun shares(parts: DoubleArray): DoubleArray {
        val total = parts.indices.filter { it != ConsumptionLearner.COLD }.sumOf { parts[it] }
        return DoubleArray(ConsumptionLearner.N) { if (total > 0) parts[it] / total else 0.0 }
    }
}
