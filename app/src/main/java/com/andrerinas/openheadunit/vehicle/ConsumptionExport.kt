package com.andrerinas.openheadunit.vehicle

import android.content.Context
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.BuildConfig
import com.andrerinas.openheadunit.utils.CompatibilityReport
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * What the consumption learning found, to post on GitHub and compare cars: the car (firmware,
 * version, battery and its health), the country, each correction with its uncertainty and the
 * trips that taught it, the distance and temperatures behind them, and how Maps' forecasts came
 * out. From many cars, the starting model of each MG4 version can be set.
 *
 * Nothing that identifies the person or the car: no VIN, no place, no date finer than the month,
 * no phone, no trip one by one.
 */
object ConsumptionExport {
    /** The export's format, raised when a field changes meaning. */
    const val FORMAT = 1

    /** The corrections' names, in ConsumptionLearner's order. */
    val NAMES = listOf("rolling", "cold", "air", "heat", "cool", "reserve")

    /**
     * The export stays below this: a QR code of version 22 at most (105 modules), that [QR_DP] shows
     * at 3 pixels per module on the car's 160 dpi screen.
     */
    const val MAX_CHARS = 1_000
    const val QR_DP = 340

    /** The air density of the model's C = ½ · 1.225 · CdA, kg/m³. */
    private const val RHO = 1.225

    /** Before this, the head unit's clock is not set yet (it boots at 2019): no month. */
    private const val CLOCK_SET_MS = 1_767_225_600_000L

    /** What the car tells of itself, all optional. */
    class Car(
        /** The head unit's firmware, as in the compatibility report. */
        val firmware: String? = null,
        /** The car's model code, as in the compatibility report. */
        val model: String? = null,
        /** The battery type code of the car's configuration (EVHardware.getBatteryTypeCode). */
        val batteryCode: Int? = null,
        val battery: BatteryCapacityResolver.Resolved? = null,
    )

    /** The other apps' learning for the export: its state, journal, speed mix and margin. */
    class Other(
        val state: ConsumptionLearner.State,
        val entries: List<ConsumptionLearning.Entry>,
        val mix: OwnLearning.Mix,
        val marginPercent: Int,
    )

    /**
     * The export of [state] and its [entries] (the journal), for [car] in [country]; with the other
     * apps' learning ([other]) once it learned or tried something.
     */
    fun build(
        state: ConsumptionLearner.State,
        entries: List<ConsumptionLearning.Entry>,
        car: Car,
        marginPercent: Int,
        country: String?,
        month: String?,
        app: String,
        other: Other? = null,
    ): JSONObject = JSONObject().apply {
        put("format", FORMAT)
        put("app", app)
        month?.let { put("month", it) }
        country?.let { put("country", it) }
        val variant = Mg4Variant.entries.firstOrNull { it.key == state.variant || it.label == state.variant }
        put("car", JSONObject().apply {
            car.firmware?.let { put("firmware", it) }
            car.model?.let { put("model", it) }
            (variant?.key ?: state.variant)?.let { put("version", it) }
            car.batteryCode?.let { put("batteryCode", it) }
            car.battery?.let { b ->
                b.pack?.let { put("pack", it) }
                put("netKwh", round(b.netKwh.toDouble(), 10))
                put("netSource", b.netSource.name.lowercase(Locale.US))
                b.measuredKwh?.let { put("measuredKwh", round(it.toDouble(), 10)) }
                put("soh", round(b.sohPercent.toDouble(), 10))
                put("sohSource", b.sohSource.name.lowercase(Locale.US))
            }
            variant?.let {
                put("heatPump", Mg4MapsEnergyModel.hasHeatPump(it))
                put("massKg", Mg4MapsEnergyModel.massKg(it))
            }
        })
        put("learning", JSONObject().apply {
            put("state", stateName(state))
            put("base", state.base)
            put("margin", marginPercent)
            put("trips", state.learned)
            put("rejected", state.rejected)
            put("km", Math.round(state.km))
            put("km90", Math.round(state.fastKm))
            if (state.tempMin != null && state.tempMax != null) {
                put("tempC", JSONArray().put(round(state.tempMin!!, 10)).put(round(state.tempMax!!, 10)))
            }
            if (state.paceHabit > 0) put("pace", round(sqrt(state.paceHabit), 1000))
            if (state.capacityWh > 0) put("sentKwh", round(state.capacityWh / 1000.0, 10))
            put("coefficients", JSONObject().apply {
                for (k in 0 until ConsumptionLearner.N) put(NAMES[k], JSONObject().apply {
                    put("x", round(exp(state.theta[k]), 1000))
                    put("sd", round(state.sigma(k), 1000))
                    put("trips", state.informed[k])
                })
            })
            // The same in physical terms, at 20 °C, to compare with the cars' published figures.
            put("crr", round(Mg4MapsEnergyModel.ROLLING_BASE * exp(state.theta[ConsumptionLearner.ROLLING]), 100_000))
            put("cdA", round(2 * Mg4MapsEnergyModel.C_BASE * exp(state.theta[ConsumptionLearner.AIR]) / RHO, 1000))
        })
        ConsumptionLearning.accuracy(entries)?.let { (gap, without) ->
            put("maps", JSONObject().apply {
                put("trips", entries.count { it.gapPercent != null && it.outcome in ConsumptionLearning.COUNTED }
                    .coerceAtMost(ConsumptionLearning.ACCURACY_TRIPS))
                put("gap", round(gap, 100))
                without?.let { put("without", round(it, 100)) }
            })
        }
        if (entries.isNotEmpty()) {
            put("journal", JSONObject().apply {
                entries.groupingBy { it.outcome }.eachCount().toSortedMap().forEach { (outcome, n) -> put(outcome, n) }
            })
        }
        // MG4Link's own figure with the other apps (#114): its coefficients in NAMES' order, its
        // speed mix per band of the average speed and how it came out, as much as the QR code holds.
        other?.takeIf { it.state.learned > 0 || it.entries.isNotEmpty() }?.let { o ->
            val s = o.state
            put("other", JSONObject().apply {
                put("state", stateName(s))
                put("trips", s.learned)
                put("km", Math.round(s.km))
                put("margin", o.marginPercent)
                put("x", JSONArray().also { a -> s.theta.forEach { a.put(round(exp(it), 100)) } })
                put("sd", JSONArray().also { a -> (0 until ConsumptionLearner.N).forEach { a.put(round(s.sigma(it), 100)) } })
                put("mix", JSONArray().also { a -> o.mix.factors.forEach { a.put(round(it, 100)) } })
                put("mixTrips", JSONArray().also { a -> o.mix.trips.forEach { a.put(it) } })
                if (s.paceHabit > 0) put("pace", round(sqrt(s.paceHabit), 1000))
                OwnLearning.accuracy(o.entries)?.let { (gap, without) ->
                    put("gap", round(gap, 100))
                    without?.let { put("without", round(it, 100)) }
                }
            })
        }
        // Saved as a readable .txt file on USB / Download/, so keep every coefficient intact.
    }

    private fun stateName(state: ConsumptionLearner.State): String = when {
        state.check -> "check"
        state.frozen -> "frozen"
        state.observing -> "observing"
        else -> "active"
    }

    /** The other apps' figures dropped, least needed first, until the export fits [MAX_CHARS]. */
    private fun fit(export: JSONObject) {
        val other = export.optJSONObject("other") ?: return
        for (key in listOf("without", "pace", "km", "sd", "mixTrips", "margin", "state", "gap", "trips")) {
            if (export.toString().length < MAX_CHARS) return
            other.remove(key)
        }
        if (export.toString().length >= MAX_CHARS) export.remove("other")
    }

    /** The export as it stands now. */
    fun collect(context: Context): JSONObject {
        val settings = App.provide(context).settings
        val car = Car(
            firmware = CompatibilityReport.prop("ro.build.mt2712.version") ?: android.os.Build.DISPLAY,
            model = CompatibilityReport.prop("ro.product.carmode"),
            batteryCode = runCatching { BatteryCapacityResolver.carBatteryType() }.getOrNull(),
            battery = runCatching { BatteryCapacityResolver.current(context) }.getOrNull(),
        )
        val (state, entries) = ConsumptionLearning.both(context)
        val (otherState, otherEntries) = OwnLearning.both(context)
        val other = Other(otherState, otherEntries, OwnLearning.mixSnapshot(context), settings.otherAppsMarginPercent)
        return build(state, entries, car, settings.consumptionMarginPercent, country(), month(), BuildConfig.VERSION_NAME, other)
    }

    /** The country of the head unit's time zone, else of its language; no finer. */
    internal fun country(): String? {
        val zone = runCatching { android.icu.util.TimeZone.getRegion(java.util.TimeZone.getDefault().id) }.getOrNull()
        return (zone?.takeIf { it.length == 2 } ?: Locale.getDefault().country.takeIf { it.length == 2 })?.uppercase(Locale.US)
    }

    private fun month(): String? {
        val now = System.currentTimeMillis()
        return if (now < CLOCK_SET_MS) null else SimpleDateFormat("yyyy-MM", Locale.US).format(Date(now))
    }

    private fun round(v: Double, by: Int): Double = Math.round(v * by).toDouble() / by
}
