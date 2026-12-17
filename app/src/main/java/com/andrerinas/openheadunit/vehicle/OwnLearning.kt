package com.andrerinas.openheadunit.vehicle

import android.content.Context
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.utils.Settings
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.exp
import kotlin.math.ln

/**
 * The consumption learning for the other apps (#114): while Waze or any app that sends no forecast
 * guides, MG4Link works out the battery at the next stop itself (ArrivalBattery), and this learning
 * corrects that figure, never what Maps is sent: kept apart from [ConsumptionLearning].
 *
 * The same six corrections as Maps' ([GuidedLearning]), but learned from MG4Link's own model
 * replayed on how the car was really driven (its speeds, climate and temperature, stretch by
 * stretch) against the battery: they describe the car, without Google's ways. And one thing of its
 * own, the speed mix: MG4Link's figure only knows the app's distance and time left, so it takes the
 * air drag at their average speed, which a trip mixing town and fast roads, or stops, makes too low.
 * The mix learns by how much, per band of that average speed ([ConsumptionTrip.mixOf]).
 */
object OwnLearning : GuidedLearning(
    stateFile = "other.json", journalFile = "other_journal.json", headerKey = "otherLearning",
    name = "other apps' learning", gapLabel = "MG4Link", own = true,
) {
    /** What the trip header holds about this learning when the trip started. */
    const val HEADER = "otherLearning"

    /** The speed mix's bands: the app's average speed to the end, as [ConsumptionTrip.band]. */
    const val MIX_BANDS = 3

    /** Bounds of the speed mix. */
    const val MIX_LOW = 0.8
    const val MIX_HIGH = 3.0

    /** A trip's weight in the speed mix: 1/2 for the first, then less, never under this. */
    private const val MIX_WEIGHT_MIN = 0.1

    /** The speed mix per band (log, ×1 at the start) and the trips that measured it. */
    private val mixTheta = DoubleArray(MIX_BANDS)
    private val mixTrips = IntArray(MIX_BANDS)

    override fun enabled(settings: Settings): Boolean = settings.otherAppsLearning && settings.batteryForGoogleMaps

    override fun margin(settings: Settings): Double = settings.otherAppsMarginPercent / 100.0

    override fun live(): Float = ConsumptionLearning.ownLive()

    /** Exact: what MG4Link's figure was at the start without the learning, recorded with it. */
    override fun gapWithout(result: ConsumptionTrip.Result, offsets: DoubleArray, capacityWh: Int): Double? {
        val raw = result.rawPredictedWh ?: return null
        val real = result.whole?.realWh ?: return null
        return (raw - real) / capacityWh * 100
    }

    override fun extraToJson(json: JSONObject) {
        json.put("mix", JSONArray().also { a -> mixTheta.forEach { a.put(it) } })
        json.put("mixTrips", JSONArray().also { a -> mixTrips.forEach { a.put(it) } })
    }

    override fun extraFromJson(json: JSONObject?) {
        restartExtra()
        val mix = json?.optJSONArray("mix")?.takeIf { it.length() == MIX_BANDS } ?: return
        val trips = json.optJSONArray("mixTrips")
        for (b in 0 until MIX_BANDS) {
            val v = mix.optDouble(b, 0.0)
            mixTheta[b] = if (v.isFinite()) v.coerceIn(ln(MIX_LOW), ln(MIX_HIGH)) else 0.0
            mixTrips[b] = trips?.optInt(b, 0)?.coerceAtLeast(0) ?: 0
        }
    }

    override fun restartExtra() {
        mixTheta.fill(0.0)
        mixTrips.fill(0)
    }

    /** Each band measured on the trip moves its mix toward it, less as its trips add up. */
    override fun learnExtra(result: ConsumptionTrip.Result) {
        val measured = result.mix ?: return
        for (b in 0 until MIX_BANDS) {
            val m = measured.getOrNull(b)?.takeIf { it.isFinite() && it > 0 } ?: continue
            val z = ln(m).coerceIn(ln(MIX_LOW), ln(MIX_HIGH))
            val weight = maxOf(1.0 / (mixTrips[b] + 2), MIX_WEIGHT_MIN)
            mixTheta[b] = (mixTheta[b] + weight * (z - mixTheta[b])).coerceIn(ln(MIX_LOW), ln(MIX_HIGH))
            mixTrips[b]++
        }
    }

    /**
     * The speed mix applied now, per band (×1 for a band never measured); null while the learning
     * is not applied (off, the first trips, a check, test values).
     */
    @Synchronized
    fun mix(context: Context): DoubleArray? {
        appliedTheta(context, App.provide(context).settings) ?: return null
        return DoubleArray(MIX_BANDS) { exp(mixTheta[it]) }
    }

    /** For the screen and the export: the speed mix learned, per band, and the trips that measured it. */
    class Mix(val factors: DoubleArray, val trips: IntArray)

    @Synchronized
    fun mixSnapshot(context: Context): Mix {
        state(context)
        return Mix(DoubleArray(MIX_BANDS) { exp(mixTheta[it]) }, mixTrips.copyOf())
    }

    /** For the live pace while another app guides: whether this learning is on, its usual pace², whether to correct. */
    class PaceInputs(val on: Boolean, val habit: Double, val apply: Boolean)

    @Synchronized
    fun paceInputs(context: Context): PaceInputs {
        val settings = App.provide(context).settings
        if (!enabled(settings)) return PaceInputs(false, 0.0, false)
        val s = state(context)
        return PaceInputs(true, s.paceHabit, appliedTheta(context, settings) != null)
    }
}
