package com.andrerinas.openheadunit.vehicle

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * The arithmetic of the consumption learning (study of 13 Dec 2026, annex A): six corrections of
 * the model sent to Google Maps, kept as logarithms (k = e^θ, ×1 at the start) and learned by a
 * bounded Kalman filter from Maps' own forecasts against the battery really used. Only Maps'
 * forecast against the real battery calibrates: MG4Link's own model only says how a forecast
 * splits between the six parts, so that each error goes to the parts that weigh in it.
 *
 * Pure: [ConsumptionLearning] keeps the state on disk and feeds it trips.
 */
object ConsumptionLearner {
    const val N = 6
    const val ROLLING = 0
    const val COLD = 1
    const val AIR = 2
    const val HEAT = 3
    const val COOL = 4
    const val RESERVE = 5

    /** Uncertainty at the start (log), and never above it. */
    val S0 = doubleArrayOf(0.08, 0.25, 0.08, 0.25, 0.25, 0.40)

    /** Drift allowed per trip (log): seasons, tyres, a change of Google's own computation. */
    val Q = doubleArrayOf(0.003, 0.01, 0.003, 0.01, 0.01, 0.02)

    /** Bounds of each multiplier: never an absurd value. */
    val LOW = doubleArrayOf(0.85, 0.50, 0.85, 0.60, 0.60, 0.30)
    val HIGH = doubleArrayOf(1.20, 1.50, 1.25, 1.60, 1.80, 2.00)

    /** At most this change of a coefficient (log) over one trip, all its measurements together. */
    const val STEP = 0.03

    /** Trips learned before anything learned is sent to Maps. */
    const val WARMUP = 5

    /** A measurement this many standard deviations off is left out; between 2 and this, it counts less. */
    const val OUTLIER = 3.5
    private const val DOWNWEIGHT = 2.0

    /** Noise of one trip's error (log): the day's conditions, the battery's own estimate, its % read twice, the reserve. */
    private const val CONDITIONS = 0.05
    private const val CONDITIONS_BAND = 0.06
    private const val GAUGE = 0.03
    /** The % read to the tenth: its own noise, about a step. */
    private const val PERCENT_STEP = 0.001
    /** The % read whole: rounded each time, 1 %/√12 at both ends. */
    private val WHOLE_PERCENT = 0.01 / sqrt(12.0)
    private const val RESERVE_SPREAD = 0.35

    /** A coefficient counts a trip as informing it from this share of the forecast on. */
    const val INFORMS = 0.05

    /**
     * Two reference trips, as shares of their forecast: a daily trip, heated, and a motorway one.
     * If the corrections ever move either beyond [NET_LOW]..[NET_HIGH] of the base model, learning
     * stops, nothing learned is sent and the screen says to check (the last guard against a fault).
     */
    private val REFERENCES = listOf(
        doubleArrayOf(0.45, 0.05, 0.40, 0.05, 0.0, 0.05),
        doubleArrayOf(0.31, 0.02, 0.65, 0.02, 0.0, 0.01),
    )
    const val NET_LOW = 0.85
    const val NET_HIGH = 1.25

    /** What became of a measurement. */
    enum class Fate { USED, HALF, OUTLIER }

    /**
     * One comparison of Maps' forecast with the battery: [predictedWh] forecast by Maps (start
     * reserve included), [realWh] really used, [h] the share of each of the six parts in that
     * forecast (the rolling share includes the cold one, which only scales part of it), and
     * whether it is one speed band of a trip ([band] 0 town, 1 road, 2 motorway) or the whole trip (-1).
     */
    class Measurement(val predictedWh: Double, val realWh: Double, val h: DoubleArray, val band: Int = -1) {
        val valid: Boolean
            get() = predictedWh > 0 && realWh > 0 && predictedWh.isFinite() && realWh.isFinite() &&
                h.size == N && h.all { it.isFinite() && it >= 0.0 && it <= 1.5 }
    }

    /** The learned corrections and what goes with them; one for the car. */
    class State(
        val theta: DoubleArray = DoubleArray(N),
        val p: Array<DoubleArray> = prior(),
        /** Trips that taught something: the first [WARMUP] are observed only. */
        var learned: Int = 0,
        /** Per coefficient, the trips that informed it ([INFORMS]). */
        val informed: IntArray = IntArray(N),
        var rejected: Int = 0,
        var km: Double = 0.0,
        /** Day of the last trip learned, yyyy-MM-dd. */
        var lastDay: String? = null,
        var frozen: Boolean = false,
        /** The guard against a fault tripped ([REFERENCES]): frozen, nothing learned is sent. */
        var check: Boolean = false,
        var capacityWh: Int = 0,
        var variant: String? = null,
        /** The usual motorway pace against Google's, squared; 0 until measured. */
        var paceHabit: Double = 0.0,
        var paceTrips: Int = 0,
        /**
         * Changed whenever what is sent to Maps changes outside a trip's end (reset, margin, option):
         * a trip that saw it change teaches nothing.
         */
        var stamp: Int = 0,
        var base: Int = BASE_VERSION,
        /** Of [km], those driven at 90 km/h or more (each trip's share of its whole distance). */
        var fastKm: Double = 0.0,
        /** The coldest and the warmest trip learned, °C; null before any. */
        var tempMin: Double? = null,
        var tempMax: Double? = null,
        /** The last trip read, so that a trip read again after a cut of the power teaches nothing more. */
        var lastTrip: String? = null,
        /** Another version of the car, read on the last trip only: a second trip in a row starts again. */
        var otherVariant: String? = null,
    ) {
        val observing: Boolean get() = learned < WARMUP

        fun copy(): State = State(theta.copyOf(), Array(N) { p[it].copyOf() }, learned, informed.copyOf(), rejected,
            km, lastDay, frozen, check, capacityWh, variant, paceHabit, paceTrips, stamp, base, fastKm, tempMin, tempMax,
            lastTrip, otherVariant)

        fun sigma(k: Int): Double = sqrt(p[k][k].coerceAtLeast(0.0))
    }

    /** The version of the base model the corrections apply to: a new one starts them again. */
    const val BASE_VERSION = 1

    fun prior(): Array<DoubleArray> = Array(N) { i -> DoubleArray(N) { j -> if (i == j) S0[i] * S0[i] else 0.0 } }

    /**
     * What was sent against the base model, per part (log): the corrections and the margin with the
     * learning applied; [TODAY] with the model MG4Link sends without it (its own +5 % on the road
     * load, the climate table and the start reserve as they are).
     */
    fun offsets(theta: DoubleArray, margin: Double): DoubleArray {
        val m = ln(1 + margin)
        return DoubleArray(N) { if (it == COLD) theta[it] else theta[it] + m }
    }

    val TODAY: DoubleArray
        get() = doubleArrayOf(
            ln(Mg4MapsEnergyModel.ROLLING.toDouble() / Mg4MapsEnergyModel.ROLLING_BASE), 0.0,
            ln(Mg4MapsEnergyModel.C.toDouble() / Mg4MapsEnergyModel.C_BASE), 0.0, 0.0, 0.0,
        )

    /** Result of one trip: what became of each measurement and how much each coefficient moved. */
    class Update(val fates: List<Fate>, val delta: DoubleArray) {
        val used: Boolean get() = fates.any { it != Fate.OUTLIER }
        val half: Boolean get() = fates.isNotEmpty() && fates.none { it == Fate.USED } && fates.any { it == Fate.HALF }
    }

    /**
     * Learns from one trip's measurements, made with what was sent against the base model
     * ([offsets], log per part), on a battery of [capacityWh] as sent to Maps, its % read to the
     * tenth or whole ([precisePercent]). Changes [state] in place.
     */
    fun learn(state: State, measurements: List<Measurement>, offsets: DoubleArray, capacityWh: Int, precisePercent: Boolean = true): Update {
        val theta = state.theta
        val p = state.p
        val before = theta.copyOf()
        // Drift allowed between trips, the uncertainty never above the start's.
        for (k in 0 until N) p[k][k] += Q[k] * Q[k]
        capUncertainty(p)
        val fates = mutableListOf<Fate>()
        val informedNow = BooleanArray(N)
        for (m in measurements) {
            if (!m.valid) { fates += Fate.OUTLIER; continue }
            val h = m.h
            // The error as sent, brought back to the base model, less what the corrections already say.
            var y = ln(m.realWh / m.predictedWh)
            for (k in 0 until N) y += h[k] * (offsets[k] - theta[k])
            var r = noise(m.realWh, m.band >= 0, h[RESERVE], capacityWh, precisePercent)
            val ph = DoubleArray(N) { i -> (0 until N).sumOf { j -> p[i][j] * h[j] } }
            val hph = (0 until N).sumOf { h[it] * ph[it] }
            var s = hph + r
            val nu = y / sqrt(s)
            if (!nu.isFinite() || abs(nu) > OUTLIER) { fates += Fate.OUTLIER; continue }
            val fate = if (abs(nu) > DOWNWEIGHT) {
                r *= (nu / DOWNWEIGHT) * (nu / DOWNWEIGHT)
                s = hph + r
                Fate.HALF
            } else Fate.USED
            val gain = DoubleArray(N) { ph[it] / s }
            for (k in 0 until N) theta[k] += gain[k] * y
            // Joseph form, which keeps the uncertainty symmetric and positive.
            val a = Array(N) { i -> DoubleArray(N) { j -> (if (i == j) 1.0 else 0.0) - gain[i] * h[j] } }
            val ap = Array(N) { i -> DoubleArray(N) { j -> (0 until N).sumOf { l -> a[i][l] * p[l][j] } } }
            for (i in 0 until N) for (j in 0 until N) {
                p[i][j] = (0 until N).sumOf { l -> ap[i][l] * a[j][l] } + gain[i] * gain[j] * r
            }
            for (i in 0 until N) for (j in i + 1 until N) {
                val v = (p[i][j] + p[j][i]) / 2
                p[i][j] = v
                p[j][i] = v
            }
            for (k in 0 until N) if (h[k] >= INFORMS) informedNow[k] = true
            fates += fate
        }
        // At most STEP per coefficient over the trip, and always within the bounds.
        for (k in 0 until N) {
            val moved = (theta[k] - before[k]).coerceIn(-STEP, STEP)
            theta[k] = (before[k] + moved).coerceIn(ln(LOW[k]), ln(HIGH[k]))
            if (!theta[k].isFinite()) theta[k] = before[k]
        }
        if (!p.all { row -> row.all { it.isFinite() } }) {
            // Never seen; a fault would otherwise stay for good.
            val fresh = prior()
            for (i in 0 until N) fresh[i].copyInto(p[i])
        }
        val update = Update(fates, DoubleArray(N) { theta[it] - before[it] })
        if (update.used) {
            state.learned++
            for (k in 0 until N) if (informedNow[k]) state.informed[k]++
        } else if (measurements.isNotEmpty()) {
            state.rejected++
        }
        if (outsideNet(theta)) {
            state.check = true
            state.frozen = true
        }
        return update
    }

    /** Variance of one measurement's error (log). */
    fun noise(realWh: Double, band: Boolean, reserveShare: Double, capacityWh: Int, precisePercent: Boolean = true): Double {
        val conditions = if (band) CONDITIONS_BAND else CONDITIONS
        val step = if (precisePercent) PERCENT_STEP else WHOLE_PERCENT
        val percent = sqrt(2.0) * step * capacityWh / realWh.coerceAtLeast(1.0)
        val reserve = RESERVE_SPREAD * reserveShare
        return conditions * conditions + GAUGE * GAUGE + percent * percent + reserve * reserve
    }

    /** Each standard deviation brought back to at most its start, the correlations kept; rounding errors left alone. */
    fun capUncertainty(p: Array<DoubleArray>) {
        val scale = DoubleArray(N) { k ->
            val d = sqrt(p[k][k].coerceAtLeast(0.0))
            if (d > S0[k] * (1 + 1e-9)) S0[k] / d else 1.0
        }
        for (i in 0 until N) for (j in 0 until N) p[i][j] *= scale[i] * scale[j]
    }

    /** Back to the start's uncertainty, the corrections kept: after the battery's capacity changed. */
    fun reopen(state: State) {
        val fresh = prior()
        for (i in 0 until N) fresh[i].copyInto(state.p[i])
    }

    /** Either reference trip moved beyond the guard by [theta]. */
    fun outsideNet(theta: DoubleArray): Boolean = REFERENCES.any { h ->
        val factor = exp((0 until N).sumOf { h[it] * theta[it] })
        factor < NET_LOW || factor > NET_HIGH
    }

    fun toJson(state: State): JSONObject = JSONObject().apply {
        put("version", 1)
        put("base", state.base)
        put("theta", JSONArray().also { a -> state.theta.forEach { a.put(it) } })
        put("p", JSONArray().also { a -> state.p.forEach { row -> a.put(JSONArray().also { r -> row.forEach { r.put(it) } }) } })
        put("learned", state.learned)
        put("informed", JSONArray().also { a -> state.informed.forEach { a.put(it) } })
        put("rejected", state.rejected)
        put("km", state.km)
        state.lastDay?.let { put("lastDay", it) }
        put("frozen", state.frozen)
        put("check", state.check)
        put("capacityWh", state.capacityWh)
        state.variant?.let { put("variant", it) }
        put("paceHabit", state.paceHabit)
        put("paceTrips", state.paceTrips)
        put("stamp", state.stamp)
        put("fastKm", state.fastKm)
        state.tempMin?.let { put("tempMin", it) }
        state.tempMax?.let { put("tempMax", it) }
        state.lastTrip?.let { put("lastTrip", it) }
        state.otherVariant?.let { put("otherVariant", it) }
    }

    /** The state read back, or null when anything in it is missing, of the wrong size or not finite. */
    fun fromJson(json: JSONObject): State? = runCatching {
        val thetas = json.getJSONArray("theta")
        if (thetas.length() != N) return null
        val theta = DoubleArray(N) { thetas.getDouble(it) }
        val rows = json.getJSONArray("p")
        if (rows.length() != N) return null
        val p = Array(N) { i ->
            val r = rows.getJSONArray(i)
            if (r.length() != N) return null
            DoubleArray(N) { r.getDouble(it) }
        }
        if (theta.any { !it.isFinite() } || p.any { row -> row.any { !it.isFinite() } }) return null
        if ((0 until N).any { p[it][it] < 0 }) return null
        // Symmetric, and no correlation beyond 1: else not an uncertainty the filter can work with.
        for (i in 0 until N) for (j in 0 until N) {
            if (abs(p[i][j] - p[j][i]) > 1e-9 || abs(p[i][j]) > sqrt(p[i][i] * p[j][j]) * (1 + 1e-9) + 1e-15) return null
        }
        for (k in 0 until N) theta[k] = theta[k].coerceIn(ln(LOW[k]), ln(HIGH[k]))
        capUncertainty(p)
        val informed = json.optJSONArray("informed")?.let { a -> IntArray(N) { if (it < a.length()) a.getInt(it).coerceAtLeast(0) else 0 } }
            ?: IntArray(N)
        val km = json.optDouble("km", 0.0).takeIf { it.isFinite() && it >= 0 } ?: 0.0
        // A temperature range only when both ends read as temperatures, in order.
        fun temp(key: String) = if (json.has(key)) json.optDouble(key, Double.NaN).takeIf { it.isFinite() && it in -60.0..70.0 } else null
        val tempMin = temp("tempMin")
        val tempMax = temp("tempMax")
        val range = tempMin != null && tempMax != null && tempMin <= tempMax
        State(
            theta = theta,
            p = p,
            learned = json.optInt("learned", 0).coerceAtLeast(0),
            informed = informed,
            rejected = json.optInt("rejected", 0).coerceAtLeast(0),
            km = km,
            lastDay = json.optString("lastDay", "").ifEmpty { null },
            frozen = json.optBoolean("frozen", false),
            check = json.optBoolean("check", false),
            capacityWh = json.optInt("capacityWh", 0).coerceAtLeast(0),
            variant = json.optString("variant", "").ifEmpty { null },
            paceHabit = json.optDouble("paceHabit", 0.0).takeIf { it.isFinite() && it in 0.0..4.0 } ?: 0.0,
            paceTrips = json.optInt("paceTrips", 0).coerceAtLeast(0),
            stamp = json.optInt("stamp", 0),
            base = json.optInt("base", BASE_VERSION),
            fastKm = json.optDouble("fastKm", 0.0).takeIf { it.isFinite() && it >= 0 }?.coerceAtMost(km) ?: 0.0,
            tempMin = tempMin.takeIf { range },
            tempMax = tempMax.takeIf { range },
            lastTrip = json.optString("lastTrip", "").ifEmpty { null },
            otherVariant = json.optString("otherVariant", "").ifEmpty { null },
        )
    }.getOrNull()
}
