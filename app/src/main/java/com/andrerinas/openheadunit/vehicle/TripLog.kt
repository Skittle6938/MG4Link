package com.andrerinas.openheadunit.vehicle

import org.json.JSONArray
import org.json.JSONObject

/**
 * The figures of one recorded trip, for tuning the Maps energy model: no position, road or phone.
 * A new segment starts whenever the climate or the outside temperature changes, so their cost can be
 * told apart from the rest. Fed once a second by [TripRecorder].
 *
 * [typedForecast] is the battery % at arrival the driver read in Maps and typed, up to 2.3.1-beta3;
 * since then Maps' own forecasts are recorded along the way ([mapsForecasts]).
 */
class TripLog(val header: JSONObject, val typedForecast: Int?, val startPercent: Float) {

    class Segment(val climateOn: Boolean?, val tempC: Float?) {
        var seconds = 0f
        var stoppedSeconds = 0f
        var km = 0f
        var outKwh = 0f
        var regenKwh = 0f
        var modelKwh = 0f
        var modelA: Float? = null
        var modelC: Float? = null
        var modelAuxW: Int? = null
        var startPercent: Float? = null
        var endPercent: Float? = null
        val speedSeconds = FloatArray(SPEED_BUCKETS)
        val speedKm = FloatArray(SPEED_BUCKETS)
        val speedKwh = FloatArray(SPEED_BUCKETS)
        /**
         * Pack voltage against current, as running sums (n, ΣI, ΣV, ΣI², ΣI·V), to measure the pack's
         * resistance: the slope of V over I is −R. For Maps' battery-loss table (field 5).
         */
        val vi = DoubleArray(5)
        /** Seconds into the trip when the segment started. */
        var startedAtS = 0f
        /** Climb and descent from the car's GPS altitude (no position kept), m. */
        var climbM = 0f
        var descentM = 0f
        /** Kinetic energy put in by speeding up, Wh per tonne: the cost of stop-and-go. */
        var accelWhPerT = 0f
        /** Sums for averages over the samples that read: pack °C, cabin °C, set °C, fan step. */
        val sums = DoubleArray(8)
        var acOnSeconds = 0f
        var regenLevel: Int? = null
        /** Drive mode (2 Eco, 3 Normal, 4 Sport, 6 Snow, 7 Custom) at the last reading. */
        var driveMode: Int? = null
    }

    /** Readings that change slowly, taken by [TripRecorder] every few seconds. */
    class Extras(
        val altitudeM: Double? = null,
        val packTempC: Float? = null,
        val cabinTempC: Float? = null,
        val setTempC: Float? = null,
        val fanStep: Int? = null,
        val acOn: Boolean? = null,
        val regenLevel: Int? = null,
        val driveMode: Int? = null,
    )

    private var elapsedS = 0f
    private var lastSpeedMs = 0f
    private var altitudeRef: Double? = null

    /**
     * Running totals for the consumption learning (ConsumptionLearning), taken with each Maps
     * forecast: the battery's net energy (out less regeneration, Wh) in all and when the car last
     * moved, and while moving the sum of v² × distance ((m/s)² km, the air term's work), the time
     * (s), and the heating and A/C power of the base model's table (W s, above the electronics).
     * The pace against Google's measured on fast roads ([ConsumptionLearning] habit): pace² × s, s.
     */
    class Totals {
        var netWh = 0.0
        var netAtMoveWh = 0.0
        var v2Km = 0.0
        var movingS = 0.0
        var heatWs = 0.0
        var coolWs = 0.0
        var pace2S = 0.0
        var paceS = 0.0
    }

    val totals = Totals()

    fun addPace(pace2S: Double, seconds: Double) {
        if (pace2S.isFinite() && seconds.isFinite() && seconds > 0) {
            totals.pace2S += pace2S
            totals.paceS += seconds
        }
    }

    val segments = mutableListOf<Segment>()

    /**
     * Maps' own forecasts during the trip (protocol above 5.0), one per forecast it sent, in the
     * order of [FORECAST_FIELDS]: seconds in, km driven, the car's battery % then, the energy
     * MG4Link had sent Maps (Wh, start reserve taken off), km and energy (Wh) at the next stop, at
     * the destination, and the charges Maps plans. -1 when unknown. No position.
     */
    val mapsForecasts = mutableListOf<DoubleArray>()

    /**
     * What Maps had last been sent when it made a forecast, for the consumption learning: the start
     * reserve held back from the energy, and the model, null when it changed too recently to be
     * sure Maps' forecast came from it.
     */
    class Sent(
        val reserveWh: Int,
        /** Rolling force (N) and air drag (N/(m/s)²) at the wheels, as Model.a and Model.c. */
        val a: Float?,
        val c: Float?,
        /** The sum of the climate table's rows (W): only to see the table change. */
        val auxW: Int?,
        val tempC: Float?,
        /** The live air correction sent with it (1 = none). */
        val live: Float?,
    )

    fun addMapsForecast(percent: Float?, sentWh: Int?, forecast: MapsEnergyForecast.Forecast, sent: Sent? = null) {
        val next = forecast.nextStop
        addRow(percent, sentWh, next?.meters, next?.energyWh, forecast.totalMeters, forecast.destinationWh,
            forecast.chargingStops, next?.seconds?.toLong(), sent, own = false)
    }

    /**
     * MG4Link's own forecast while another app guides (Waze...), for the other apps' learning (#114):
     * [arrivalWh] left [meters] and [seconds] away, in the same row as Maps' with "own" set, and
     * [rawWh] the same without the learning.
     */
    fun addOwnForecast(percent: Float?, sentWh: Int?, meters: Int, seconds: Long, arrivalWh: Int, sent: Sent?, rawWh: Int? = null) {
        addRow(percent, sentWh, meters, arrivalWh, meters, arrivalWh, 0, seconds, sent, own = true, rawWh)
    }

    private fun addRow(
        percent: Float?, sentWh: Int?, nextMeters: Int?, nextWh: Int?, destMeters: Int, destWh: Int?, charges: Int,
        nextSeconds: Long?, sent: Sent?, own: Boolean, rawWh: Int? = null,
    ) {
        if (mapsForecasts.size >= MAX_FORECASTS) return
        val t = totals
        mapsForecasts += doubleArrayOf(
            round1(elapsedS), round1(totalKm), percent?.let { round1(it) } ?: -1.0, (sentWh ?: -1).toDouble(),
            nextMeters?.let { round1(it / 1000f) } ?: -1.0, (nextWh ?: -1).toDouble(),
            round1(destMeters / 1000f), (destWh ?: -1).toDouble(),
            charges.toDouble(),
            round1(t.netWh), round1(t.v2Km), round1(t.movingS), Math.round(t.heatWs).toDouble(), Math.round(t.coolWs).toDouble(),
            (sent?.reserveWh ?: -1).toDouble(), sent?.a?.let { round1(it.toDouble()) } ?: -1.0,
            sent?.c?.let { Math.round(it * 10_000.0) / 10_000.0 } ?: -1.0, (sent?.auxW ?: -1).toDouble(),
            sent?.tempC?.let { round1(it.toDouble()) } ?: NO_TEMP,
            (nextSeconds ?: -1).toDouble(), sent?.live?.let { Math.round(it * 1000.0) / 1000.0 } ?: -1.0,
            if (own) 1.0 else 0.0, (rawWh ?: -1).toDouble(),
        )
    }

    /** The row is MG4Link's own forecast ([addOwnForecast]), not Maps'; rows before 2.3.1-beta14 are Maps'. */
    fun isOwn(f: DoubleArray): Boolean = f.size > F_OWN && f[F_OWN] == 1.0

    private fun round1(v: Double): Double = Math.round(v * 10.0) / 10.0

    private fun round1(v: Float): Double = Math.round(v * 10.0) / 10.0

    /** Maps' forecast for the place the trip ended, and where the trip was when Maps made it. */
    class MapsArrival(val atKm: Float, val atPercent: Float?, val energyWh: Int)

    /**
     * The earliest forecast Maps made for the place the trip ended: its next stop, or its
     * destination when no charge comes first, within 2 km or 5 % of where the car stopped. Null
     * when Maps forecast nothing there (no guidance, or the car stopped somewhere else).
     */
    fun mapsArrival(): MapsArrival? {
        val endKm = totalKm.toDouble()
        val tolerance = maxOf(ARRIVAL_TOLERANCE_KM, endKm * ARRIVAL_TOLERANCE)
        for (f in mapsForecasts) {
            if (f.size < BASE_FIELDS || isOwn(f)) continue
            val at = f[F_KM]
            val next = f[F_NEXT_WH].takeIf { it >= 0 && f[F_NEXT_KM] >= 0 && kotlin.math.abs(at + f[F_NEXT_KM] - endKm) <= tolerance }
            val destination = f[F_DEST_WH].takeIf {
                it >= 0 && f[F_CHARGES] == 0.0 && f[F_DEST_KM] >= 0 && kotlin.math.abs(at + f[F_DEST_KM] - endKm) <= tolerance
            }
            val wh = next ?: destination ?: continue
            return MapsArrival(at.toFloat(), f[F_PERCENT].takeIf { it >= 0 }?.toFloat(), wh.toInt())
        }
        return null
    }

    /**
     * The battery % at arrival Maps forecast: the one typed by the driver, or else Maps' own figure
     * for where the trip ended, over the capacity MG4Link sent it.
     */
    val mapsArrivalPercent: Int?
        get() = typedForecast ?: mapsArrival()?.let { m ->
            header.optDouble("capacitySentKwh", 0.0).takeIf { it > 0 }
                ?.let { MapsEnergyForecast.percent(m.energyWh, Math.round(it * 1000).toInt()) }
        }
    /** Charge when the car last moved: waiting parked afterwards is not part of the trip. */
    var arrivalPercent: Float = startPercent
        private set

    /** Seconds since the car last moved. */
    var stoppedFor = 0f
        private set

    var plugged = false

    val totalKm: Float get() = segments.sumOf { it.km.toDouble() }.toFloat()

    /** Long enough to say something about the forecast: shorter trips are mostly rounding. */
    val isRepresentative: Boolean get() = rejection() == null

    /**
     * Why the trip can't check Maps' forecast, or null when it can: Maps forecast where it ended,
     * and from that forecast on the car drove at least [MIN_KM] or used [MIN_DROP_PERCENT], either
     * one (the owner's choice, 14 Dec).
     */
    fun rejection(): String? {
        if (typedForecast != null) {
            return if (totalKm < MIN_KM && startPercent - arrivalPercent < MIN_DROP_PERCENT) "too short" else null
        }
        val m = mapsArrival() ?: return if (mapsForecasts.none { !isOwn(it) }) "no Maps forecast" else "no Maps forecast for where it ended"
        return if (totalKm - m.atKm < MIN_KM && (m.atPercent ?: startPercent) - arrivalPercent < MIN_DROP_PERCENT) "too short"
            else null
    }

    fun tick(
        dtS: Float, speedKmh: Float, powerW: Float?, percent: Float?, tempC: Float?, climateOn: Boolean?, model: Model?,
        volts: Float? = null, amps: Float? = null, extras: Extras? = null, heatW: Float = 0f, coolW: Float = 0f,
    ) {
        val current = segmentFor(climateOn, tempC, percent, model)
        if (current.seconds == 0f && current.km == 0f) current.startedAtS = elapsedS
        elapsedS += dtS
        val speedMs = speedKmh / 3.6f
        if (speedMs > lastSpeedMs) current.accelWhPerT += (speedMs * speedMs - lastSpeedMs * lastSpeedMs) * 1000f / 2f / 3600f
        lastSpeedMs = speedMs
        extras?.let { x ->
            x.altitudeM?.let { alt ->
                // 3 m hysteresis: GPS altitude jitters by a few metres.
                val ref = altitudeRef
                if (ref == null) altitudeRef = alt
                else if (alt - ref >= 3.0) { current.climbM += (alt - ref).toFloat(); altitudeRef = alt }
                else if (ref - alt >= 3.0) { current.descentM += (ref - alt).toFloat(); altitudeRef = alt }
            }
            val s = current.sums
            x.packTempC?.let { s[0] += it.toDouble(); s[1] += 1.0 }
            x.cabinTempC?.let { s[2] += it.toDouble(); s[3] += 1.0 }
            x.setTempC?.let { s[4] += it.toDouble(); s[5] += 1.0 }
            x.fanStep?.let { s[6] += it.toDouble(); s[7] += 1.0 }
            x.regenLevel?.let { current.regenLevel = it }
            x.driveMode?.let { current.driveMode = it }
        }
        if (extras?.acOn == true) current.acOnSeconds += dtS
        if (volts != null && amps != null && volts in 100f..900f && amps in -600f..600f) {
            val v = current.vi
            v[0] += 1.0; v[1] += amps.toDouble(); v[2] += volts.toDouble(); v[3] += amps.toDouble() * amps; v[4] += amps.toDouble() * volts
        }
        val moving = speedKmh >= MOVING_KMH
        current.seconds += dtS
        if (moving) stoppedFor = 0f else {
            current.stoppedSeconds += dtS
            stoppedFor += dtS
        }
        val km = speedKmh * dtS / 3600f
        current.km += km
        val kwh = (powerW ?: 0f) * dtS / 3_600_000f
        if (kwh >= 0f) current.outKwh += kwh else current.regenKwh -= kwh
        if (kwh.isFinite()) totals.netWh += kwh * 1000.0
        if (moving) {
            totals.netAtMoveWh = totals.netWh
            totals.movingS += dtS
            totals.v2Km += speedMs.toDouble() * speedMs * km
            if (heatW > 0f) totals.heatWs += heatW.toDouble() * dtS
            if (coolW > 0f) totals.coolWs += coolW.toDouble() * dtS
        }
        model?.let { current.modelKwh += it.watts(speedKmh) * dtS / 3_600_000f }
        val bucket = bucketOf(speedKmh)
        current.speedSeconds[bucket] += dtS
        current.speedKm[bucket] += km
        current.speedKwh[bucket] += kwh
        percent?.let {
            if (current.startPercent == null) current.startPercent = it
            current.endPercent = it
            if (moving) arrivalPercent = it
        }
    }

    private fun segmentFor(climateOn: Boolean?, tempC: Float?, percent: Float?, model: Model?): Segment {
        val last = segments.lastOrNull()
        if (last != null && last.climateOn == climateOn && sameTemp(last.tempC, tempC)) return last
        return Segment(climateOn, tempC).also {
            it.startPercent = percent
            it.modelA = model?.a
            it.modelC = model?.c
            it.modelAuxW = model?.auxW
            segments += it
        }
    }

    private fun sameTemp(a: Float?, b: Float?): Boolean =
        a == b || (a != null && b != null && kotlin.math.abs(a - b) < TEMP_STEP_C)

    /** What the model sent to Maps expects, for comparing with what the battery really gave. */
    class Model(val a: Float, val c: Float, val auxW: Int, val watts: (Float) -> Float)

    fun toJson(reason: String? = null): JSONObject = JSONObject(header.toString()).apply {
        put("schema", SCHEMA)
        put("mapsArrivalPercent", mapsArrivalPercent ?: JSONObject.NULL)
        put("mapsArrivalSource", if (typedForecast != null) "typed" else "maps")
        mapsArrival()?.let { put("mapsArrivalAtKm", it.atKm.toDouble()) }
        put("startPercent", startPercent.toDouble())
        put("arrivalPercent", arrivalPercent.toDouble())
        put("km", totalKm.toDouble())
        put("plugged", plugged)
        reason?.let { put("endReason", it) }
        put("totals", JSONObject().apply {
            put("netWh", totals.netWh)
            put("netAtMoveWh", totals.netAtMoveWh)
            put("v2Km", totals.v2Km)
            put("movingS", totals.movingS)
            put("heatWs", totals.heatWs)
            put("coolWs", totals.coolWs)
            put("pace2S", totals.pace2S)
            put("paceS", totals.paceS)
        })
        if (mapsForecasts.isNotEmpty()) {
            put("mapsForecastFields", JSONArray(FORECAST_FIELDS))
            put("mapsForecasts", JSONArray().also { list ->
                mapsForecasts.forEach { f -> list.put(JSONArray().also { a -> f.forEach { a.put(it) } }) }
            })
        }
        put("speedBucketsKmh", JSONArray(SPEED_EDGES.toList()))
        put("segments", JSONArray().also { list ->
            segments.forEach { s ->
                list.put(JSONObject().apply {
                    put("climateOn", s.climateOn ?: JSONObject.NULL)
                    put("tempC", s.tempC?.toDouble() ?: JSONObject.NULL)
                    put("seconds", s.seconds.toDouble())
                    put("stoppedSeconds", s.stoppedSeconds.toDouble())
                    put("km", s.km.toDouble())
                    put("outKwh", s.outKwh.toDouble())
                    put("regenKwh", s.regenKwh.toDouble())
                    put("modelKwh", s.modelKwh.toDouble())
                    put("modelA", s.modelA?.toDouble() ?: JSONObject.NULL)
                    put("modelC", s.modelC?.toDouble() ?: JSONObject.NULL)
                    put("modelAuxW", s.modelAuxW ?: JSONObject.NULL)
                    put("startPercent", s.startPercent?.toDouble() ?: JSONObject.NULL)
                    put("endPercent", s.endPercent?.toDouble() ?: JSONObject.NULL)
                    put("speedSeconds", floats(s.speedSeconds))
                    put("speedKm", floats(s.speedKm))
                    put("speedKwh", floats(s.speedKwh))
                    put("startedAtS", s.startedAtS.toDouble())
                    put("climbM", s.climbM.toDouble())
                    put("descentM", s.descentM.toDouble())
                    put("accelWhPerT", s.accelWhPerT.toDouble())
                    put("acOnSeconds", s.acOnSeconds.toDouble())
                    put("regenLevel", s.regenLevel ?: JSONObject.NULL)
                    put("driveMode", s.driveMode ?: JSONObject.NULL)
                    avg(s.sums, 0)?.let { put("packTempC", it) }
                    avg(s.sums, 2)?.let { put("cabinTempC", it) }
                    avg(s.sums, 4)?.let { put("setTempC", it) }
                    avg(s.sums, 6)?.let { put("fanStep", it) }
                    put("sums", JSONArray().also { a -> s.sums.forEach { a.put(it) } })
                    if (s.vi[0] > 0) {
                        put("vi", JSONArray().also { a -> s.vi.forEach { a.put(it) } })
                        packOhm(s.vi)?.let { put("packOhm", it) }
                    }
                })
            }
        })
    }

    private fun avg(sums: DoubleArray, at: Int): Double? =
        if (sums[at + 1] > 0) Math.round(sums[at] / sums[at + 1] * 10.0) / 10.0 else null

    /** Pack resistance from the running sums: −slope of V over I, when the current varied enough. */
    private fun packOhm(v: DoubleArray): Double? {
        val n = v[0]
        if (n < 30) return null
        val varI = v[3] / n - (v[1] / n) * (v[1] / n)
        if (varI < 25.0) return null
        val cov = v[4] / n - (v[1] / n) * (v[2] / n)
        return (-cov / varI).takeIf { it.isFinite() }
    }

    private fun floats(values: FloatArray) = JSONArray().also { a -> values.forEach { a.put(it.toDouble()) } }

    companion object {
        /** Below this, the car counts as stopped. */
        const val MOVING_KMH = 1f
        /** Kept from 10 km and 8 % used: short trips say little about a model Maps applies to whole routes. */
        const val MIN_KM = 10f
        const val MIN_DROP_PERCENT = 8f
        private const val TEMP_STEP_C = 1f
        /** One a minute for eight hours: a trip never runs longer between two saves of its file. */
        const val MAX_FORECASTS = 480
        /** How far from Maps' stop the car may end the trip, whichever is larger: 2 km or 5 %. */
        private const val ARRIVAL_TOLERANCE_KM = 2.0
        private const val ARRIVAL_TOLERANCE = 0.05
        val FORECAST_FIELDS = listOf("s", "km", "percent", "sentWh", "nextKm", "nextWh", "destKm", "destWh", "charges",
            "netWh", "v2Km", "movingS", "heatWs", "coolWs", "reserveWh", "aSentN", "cSent", "auxSentW", "tempSentC", "nextS", "live",
            "own", "rawWh")
        /** The fields up to schema 3; rows of older trips stop there. */
        const val BASE_FIELDS = 9
        const val F_S = 0
        const val F_KM = 1
        const val F_PERCENT = 2
        const val F_SENT_WH = 3
        const val F_NEXT_KM = 4
        const val F_NEXT_WH = 5
        const val F_DEST_KM = 6
        const val F_DEST_WH = 7
        const val F_CHARGES = 8
        const val F_NET_WH = 9
        const val F_V2_KM = 10
        const val F_MOVING_S = 11
        const val F_HEAT_WS = 12
        const val F_COOL_WS = 13
        const val F_RESERVE_WH = 14
        const val F_A = 15
        const val F_C = 16
        const val F_AUX_W = 17
        const val F_TEMP = 18
        const val F_NEXT_S = 19
        const val F_LIVE = 20
        /** 1: MG4Link's own forecast while another app guided (2.3.1-beta14 on). */
        const val F_OWN = 21
        /** MG4Link's own forecast: the energy left at arrival without the other apps' learning (Wh). */
        const val F_RAW_WH = 22
        /** No temperature was sent: -1 is a temperature. */
        const val NO_TEMP = 999.0
        val SPEED_EDGES = intArrayOf(0, 30, 50, 70, 90, 110, 130)
        private val SPEED_BUCKETS = SPEED_EDGES.size

        /**
         * Format of the exported file. 1: up to 2.2.7-beta2. 2: climb, pack voltage and current, A/C,
         * fan, regeneration, the energy spent speeding up (2.2.7-beta3 on), and from 2.2.7-beta16 the
         * source of the capacity, drive mode, tyre pressures and the model's rolling term. 3 (2.3.1):
         * recorded by itself, with Maps' own forecasts (mapsForecasts) instead of a typed one;
         * mapsArrivalPercent may be null. 4 (2.3.1-beta10): each forecast also holds the running
         * totals and the model sent (the consumption learning's fields), and the trip its totals.
         */
        const val SCHEMA = 4

        internal fun bucketOf(speedKmh: Float): Int =
            SPEED_EDGES.indexOfLast { speedKmh >= it }.coerceAtLeast(0)

        /** Back from a saved [toJson], after the app or the car restarted during the trip. */
        fun fromJson(json: JSONObject): TripLog {
            val header = JSONObject(json.toString()).apply {
                listOf("schema", "mapsArrivalPercent", "startPercent", "arrivalPercent", "km", "plugged",
                    "endReason", "speedBucketsKmh", "segments", "mapsArrivalSource", "mapsArrivalAtKm",
                    "mapsForecastFields", "mapsForecasts", "totals").forEach { remove(it) }
            }
            // Typed by the driver up to schema 2; from Maps' forecasts, worked out again, since.
            val typed = if (json.optString("mapsArrivalSource", "typed") == "typed" && !json.isNull("mapsArrivalPercent"))
                json.getInt("mapsArrivalPercent") else null
            val log = TripLog(header, typed, json.getDouble("startPercent").toFloat())
            log.arrivalPercent = json.getDouble("arrivalPercent").toFloat()
            log.plugged = json.optBoolean("plugged")
            json.optJSONObject("totals")?.let { t ->
                fun read(key: String) = t.optDouble(key, 0.0).takeIf { it.isFinite() } ?: 0.0
                log.totals.netWh = read("netWh")
                log.totals.netAtMoveWh = read("netAtMoveWh")
                log.totals.v2Km = read("v2Km")
                log.totals.movingS = read("movingS")
                log.totals.heatWs = read("heatWs")
                log.totals.coolWs = read("coolWs")
                log.totals.pace2S = read("pace2S")
                log.totals.paceS = read("paceS")
            }
            json.optJSONArray("mapsForecasts")?.let { list ->
                for (i in 0 until list.length()) {
                    val a = list.getJSONArray(i)
                    log.mapsForecasts += DoubleArray(a.length()) { a.getDouble(it) }
                }
            }
            val list = json.getJSONArray("segments")
            for (i in 0 until list.length()) {
                val o = list.getJSONObject(i)
                val segment = Segment(
                    if (o.isNull("climateOn")) null else o.getBoolean("climateOn"),
                    o.floatOrNull("tempC"),
                )
                segment.seconds = o.getDouble("seconds").toFloat()
                segment.stoppedSeconds = o.getDouble("stoppedSeconds").toFloat()
                segment.km = o.getDouble("km").toFloat()
                segment.outKwh = o.getDouble("outKwh").toFloat()
                segment.regenKwh = o.getDouble("regenKwh").toFloat()
                segment.modelKwh = o.getDouble("modelKwh").toFloat()
                segment.modelA = o.floatOrNull("modelA")
                segment.modelC = o.floatOrNull("modelC")
                segment.modelAuxW = if (o.isNull("modelAuxW")) null else o.getInt("modelAuxW")
                segment.startPercent = o.floatOrNull("startPercent")
                segment.endPercent = o.floatOrNull("endPercent")
                o.getJSONArray("speedSeconds").readInto(segment.speedSeconds)
                o.getJSONArray("speedKm").readInto(segment.speedKm)
                o.getJSONArray("speedKwh").readInto(segment.speedKwh)
                o.optJSONArray("vi")?.let { a -> for (k in 0 until minOf(5, a.length())) segment.vi[k] = a.getDouble(k) }
                o.optJSONArray("sums")?.let { a -> for (k in 0 until minOf(8, a.length())) segment.sums[k] = a.getDouble(k) }
                segment.startedAtS = o.optDouble("startedAtS", 0.0).toFloat()
                segment.climbM = o.optDouble("climbM", 0.0).toFloat()
                segment.descentM = o.optDouble("descentM", 0.0).toFloat()
                segment.accelWhPerT = o.optDouble("accelWhPerT", 0.0).toFloat()
                segment.acOnSeconds = o.optDouble("acOnSeconds", 0.0).toFloat()
                segment.regenLevel = if (o.has("regenLevel") && !o.isNull("regenLevel")) o.getInt("regenLevel") else null
                segment.driveMode = if (o.has("driveMode") && !o.isNull("driveMode")) o.getInt("driveMode") else null
                log.segments += segment
            }
            return log
        }

        private fun JSONObject.floatOrNull(key: String): Float? =
            if (isNull(key)) null else getDouble(key).toFloat()

        private fun JSONArray.readInto(target: FloatArray) {
            for (i in target.indices) target[i] = getDouble(i).toFloat()
        }
    }
}
