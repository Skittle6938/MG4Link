package com.andrerinas.openheadunit.vehicle

import android.content.Context
import com.andrerinas.openheadunit.utils.AppLog
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/**
 * Measures the pack's real capacity while driving, as MG4Dash does, for cars that publish neither
 * their capacity nor the energy left (SWI69 included): energy out of the pack (BMS voltage ×
 * current, regeneration counted back) divided by the drop in charge %. The drop builds up over
 * trips and days; at 15 % a sample is kept, dated. Capacity = their median weighted by drop, over
 * the last 30 days (else all of them), as MG4 Dash takes it since 18 Nov 2026: with the average,
 * the two apps showed two states of health for one car (#94). Charging and gaps are left out.
 */
object BatteryCapacityMeter {
    private const val TAG = "MG4Link"
    private const val PREFS = "battery_capacity_meter"
    const val MIN_DROP = 15f
    private const val MONTH_MS = 30L * 24 * 3600_000L
    private const val MAX_SAMPLES = 300
    /** Usable capacities a measurement can give: anything else is a faulty one. */
    private const val MIN_KWH = 30f
    private const val MAX_KWH = 100f
    /** Readings further apart than this are a gap, not a stretch of driving. */
    private const val MAX_STEP_MS = 5_000L

    /** One measurement: when, usable kWh, over what drop (%), and the distance driven meanwhile (km, when it reads). */
    data class Sample(val at: Long, val kwh: Float, val drop: Float, val km: Float? = null)

    private var accKwh = 0f
    private var accDrop = 0f
    private var loaded = false
    private var lastSoc: Float? = null
    private var usesPrecise = false
    private var lastAt = 0L

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * One reading, every second, by the same rules as MG4 Dash: pack power [powerW] (positive out),
     * charge [percent] and, when within 1.5 of it, [precisePercent], which stays the source for a
     * whole observed sequence. [nowMs] elapsed realtime, [plugged] while charging or in V2L.
     */
    @Synchronized
    fun reading(context: Context, powerW: Float?, percent: Int?, precisePercent: Float?, plugged: Boolean, nowMs: Long) {
        load(context)
        val dt = nowMs - lastAt
        lastAt = nowMs
        if (powerW == null || dt <= 0 || dt > MAX_STEP_MS || plugged) {
            lastSoc = null
            return
        }
        val precise = precisePercent?.takeIf { percent != null && abs(it - percent) < 1.5f }
        val socPercent = if (usesPrecise) precise else percent?.toFloat()
        val prev = lastSoc
        if (prev == null || socPercent == null || abs(prev - socPercent) > 2f) {
            usesPrecise = precise != null
            lastSoc = precise ?: percent?.toFloat()
            return
        }
        if (prefs(context).getFloat("acc_start_km", -1f) < 0f) {
            runCatching { com.evsuite.hardware.EVHardware.getOdometerKm() }.getOrNull()?.let {
                prefs(context).edit().putFloat("acc_start_km", it).apply()
            }
        }
        accKwh += powerW * dt / 3_600_000_000f
        accDrop += prev - socPercent
        lastSoc = socPercent
        if (accDrop < MIN_DROP) {
            if (nowMs / 30_000 != (nowMs - dt) / 30_000) save(context)
            return
        }
        val kwh = accKwh / accDrop * 100f
        if (accKwh >= 3f && kwh in MIN_KWH..MAX_KWH) {
            val odometer = runCatching { com.evsuite.hardware.EVHardware.getOdometerKm() }.getOrNull()
            // Distance driven over the sample, as MG4 Dash records it ("m").
            val startKm = prefs(context).getFloat("acc_start_km", -1f).takeIf { it >= 0f }
            val driven = if (odometer != null && startKm != null) (odometer - startKm).coerceAtLeast(0f) else null
            val list = samples(context) + Sample(System.currentTimeMillis(), kwh, accDrop, driven)
            prefs(context).edit().putString("samples", toJson(list.takeLast(MAX_SAMPLES)))
                .putFloat("acc_start_km", odometer ?: -1f).apply()
            AppLog.i("$TAG capacity sample %.1f kWh over %.1f %% and %s km".format(kwh, accDrop, driven?.let { "%.0f".format(it) } ?: "?"))
            SohHistory.log(context, "new MG4Link sample")
        } else {
            AppLog.i("$TAG capacity sample rejected: %.2f kWh for %.1f %%".format(accKwh, accDrop))
        }
        accKwh = 0f
        accDrop = 0f
        save(context)
    }

    /** Measured capacity in kWh, or null before the first sample. */
    fun capacityKwh(context: Context): Float? {
        val all = samples(context)
        val recent = all.filter { System.currentTimeMillis() - it.at < MONTH_MS }
        return weightedMedian(recent.map { it.kwh to it.drop.toDouble() })
            ?: weightedMedian(all.map { it.kwh to it.drop.toDouble() })
    }

    /**
     * The capacity in the middle of the measurements (kWh to % drop), each counting for its drop,
     * exactly as MG4 Dash: sorted by capacity, the one where half of all the drop is reached;
     * with two equal halves, between the two. One measurement far off no longer moves the result.
     */
    fun weightedMedian(list: List<Pair<Float, Double>>): Float? {
        val sorted = list.filter { it.second > 0.0 && it.first.isFinite() }.sortedBy { it.first }
        val total = sorted.sumOf { it.second }
        if (total <= 0.0) return null
        var reached = 0.0
        for ((i, x) in sorted.withIndex()) {
            reached += x.second
            if (reached * 2 == total && i + 1 < sorted.size) return (x.first + sorted[i + 1].first) / 2f
            if (reached * 2 > total) return x.first
        }
        return sorted.last().first
    }

    /** Drop built up towards the next sample, in %. */
    @Synchronized
    fun progressPercent(context: Context): Float {
        load(context)
        return accDrop.coerceAtLeast(0f)
    }


    private fun load(context: Context) {
        if (loaded) return
        val p = prefs(context)
        accKwh = p.getFloat("acc_kwh", 0f)
        accDrop = p.getFloat("acc_drop", 0f)
        loaded = true
    }

    private fun save(context: Context) {
        prefs(context).edit().putFloat("acc_kwh", accKwh).putFloat("acc_drop", accDrop).apply()
    }

    fun samples(context: Context): List<Sample> = try {
        parse(JSONArray(prefs(context).getString("samples", "[]")))
    } catch (_: Exception) {
        emptyList()
    }

    private fun parse(a: JSONArray): List<Sample> = (0 until a.length()).map { i ->
        a.getJSONObject(i).let {
            Sample(it.getLong("t"), it.getDouble("k").toFloat(), it.getDouble("d").toFloat(),
                if (it.has("o")) it.getDouble("o").toFloat() else null)
        }
    }

    /** For a backup of MG4Link's configuration: the samples, as they are kept. */
    fun backup(context: Context): JSONArray = JSONArray(toJson(samples(context)))

    /** Whether [restore] can read [samples]: a backup is checked whole before any of it is put back. */
    fun readable(samples: JSONArray?): Boolean = runCatching { samples?.let(::parse) }.isSuccess

    /**
     * The samples of a backup ([samples], from [backup]; null for none) in place of these. The drop
     * building up towards the next sample starts again: the driving since the backup is not in it.
     * What was last seen of MG4 Dash's list stays, so its next reading is not taken for a reset.
     * A sample the measurement itself would not have kept is left out.
     */
    @Synchronized
    fun restore(context: Context, samples: JSONArray?): Boolean {
        val list = runCatching { samples?.let(::parse).orEmpty() }.getOrNull() ?: return false
        val valid = list.filter { it.kwh in MIN_KWH..MAX_KWH && it.drop.isFinite() && it.drop > 0f }.takeLast(MAX_SAMPLES)
        prefs(context).edit().remove("acc_kwh").remove("acc_drop").remove("acc_start_km")
            .putString("samples", toJson(valid)).commit()
        accKwh = 0f
        accDrop = 0f
        lastSoc = null
        loaded = true
        AppLog.i("$TAG capacity samples restored from a backup: ${valid.size}")
        return true
    }

    private fun toJson(list: List<Sample>): String = JSONArray().also { a ->
        list.forEach { s ->
            a.put(JSONObject().put("t", s.at).put("k", s.kwh.toDouble()).put("d", s.drop.toDouble()).also { j ->
                s.km?.let { j.put("o", it.toDouble()) }
            })
        }
    }.toString()

    /**
     * MG4 Dash's reset button deletes its `cap_samples` (#94); the next sample starts a new list.
     * When the newest sample seen there before is gone, MG4Link forgets its own measurement too,
     * otherwise it would stand in with the old values until MG4 Dash's new one is settled.
     */
    @Synchronized
    fun followDashReset(context: Context, dashTimes: List<Long>) {
        val seen = prefs(context).getLong(DASH_NEWEST, 0L)
        val newest = dashTimes.maxOrNull() ?: 0L
        val reset = dashWasReset(seen, dashTimes)
        if (reset) {
            AppLog.i("$TAG MG4 Dash battery measurement was reset: MG4Link's own is cleared too")
            clear(context)
        }
        // An older copy (read late by another thread, or a restored backup) never moves it back.
        if (reset || newest > seen) prefs(context).edit().putLong(DASH_NEWEST, newest).apply()
    }

    /**
     * True when MG4 Dash's list holds neither [seenNewest], the newest sample seen before, nor
     * anything older: emptied, or started again since. A list with older samples only is a late or
     * restored copy, not a reset.
     */
    internal fun dashWasReset(seenNewest: Long, dashTimes: List<Long>): Boolean =
        seenNewest > 0L && dashTimes.none { it <= seenNewest }

    private const val DASH_NEWEST = "dash_newest_t"

    /** Forget the measurement (with the battery reset in Settings). */
    @Synchronized
    fun clear(context: Context) {
        prefs(context).edit().clear().apply()
        accKwh = 0f
        accDrop = 0f
        lastSoc = null
    }
}
