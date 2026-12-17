package com.andrerinas.openheadunit.vehicle

import android.content.Context
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.hud.ArrivalBattery
import com.andrerinas.openheadunit.utils.Settings
import com.evsuite.hardware.EVHardware
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.exp

/**
 * The consumption learning for Google Maps (study of 13 Dec 2026): corrections of the model sent
 * to Maps, learned from Maps' own forecasts on guided trips against the battery really used
 * ([GuidedLearning]). On by default; until the first trips are learned, or while test values are
 * on, Maps gets exactly what it gets without it.
 *
 * Trips come from [TripRecorder], which records them while the learning is on even when trips
 * aren't kept. Only trips Maps sent forecasts for teach it: those guided by another app teach the
 * other apps' learning ([OwnLearning]), kept apart (#114). Also measures the driver's pace on fast
 * roads for whichever app guides.
 */
object ConsumptionLearning : GuidedLearning(
    stateFile = "state.json", journalFile = "journal.json", headerKey = "learning", name = "consumption learning",
    gapLabel = "Maps", own = false,
) {
    const val JOURNAL_SIZE = 100

    /** The capacity sent to Maps moved this much: the corrections are kept, their uncertainty reopened. */
    const val CAPACITY_CHANGE = 0.02

    /** The trips the screen's accuracy is worked out over. */
    const val ACCURACY_TRIPS = 20

    /** What the trip header holds about the learning when the trip started. */
    const val HEADER = "learning"
    const val TEST_VALUES = "testValues"

    /** What became of a trip, as kept in the journal. */
    object Outcome {
        const val LEARNED = "learned"
        const val HALF = "half"
        const val OUTLIER = "outlier"
        const val FROZEN = "frozen"
        const val CHANGED = "changed"
        /** Another version of the car read once: left aside, a second trip in a row starts again. */
        const val OTHER_VERSION = "other_version"
    }

    /** Notes of the journal. */
    object Note {
        const val CAPACITY = "capacity"
        const val VARIANT = "variant"
        /** The state could not be read: it was set aside and the learning started again. */
        const val UNREADABLE = "unreadable"
    }

    /** Outcomes whose gap at arrival counts for the accuracy shown. */
    val COUNTED = setOf(Outcome.LEARNED, Outcome.HALF, Outcome.FROZEN)

    /** One trip of the journal: no place, no time of day. */
    class Entry(
        val day: String?,
        val km: Double,
        val fastShare: Double,
        val tempC: Double?,
        val heated: Boolean,
        val cooled: Boolean,
        /** [Outcome], or a [ConsumptionTrip.Skip] name in lower case. */
        val outcome: String,
        val bands: Int,
        /** Real battery at arrival less Maps' forecast, % of the battery; null when not measured. */
        val gapPercent: Double?,
        /** The same, estimated with the model sent without the learning. */
        val gapWithoutPercent: Double?,
        /** Change of each coefficient (log). */
        val delta: DoubleArray?,
        /** A [Note]: the battery's capacity or the car's version changed, or the state was lost. */
        val note: String?,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            day?.let { put("day", it) }
            put("km", round(km, 10))
            put("fast", round(fastShare, 100))
            tempC?.let { put("temp", it) }
            put("heated", heated)
            put("cooled", cooled)
            put("out", outcome)
            put("bands", bands)
            gapPercent?.let { put("gap", round(it, 100)) }
            gapWithoutPercent?.let { put("without", round(it, 100)) }
            delta?.let { d -> put("delta", JSONArray().also { a -> d.forEach { a.put(round(it, 100_000)) } }) }
            note?.let { put("note", it) }
        }

        companion object {
            fun fromJson(o: JSONObject): Entry? = runCatching {
                fun finite(key: String) = if (o.has(key)) o.getDouble(key).takeIf { it.isFinite() } else null
                Entry(
                    day = o.optString("day", "").ifEmpty { null },
                    km = finite("km") ?: 0.0,
                    fastShare = finite("fast") ?: 0.0,
                    tempC = finite("temp"),
                    heated = o.optBoolean("heated"),
                    cooled = o.optBoolean("cooled"),
                    outcome = o.getString("out"),
                    bands = o.optInt("bands"),
                    gapPercent = finite("gap"),
                    gapWithoutPercent = finite("without"),
                    delta = o.optJSONArray("delta")?.takeIf { it.length() == ConsumptionLearner.N }
                        ?.let { a -> DoubleArray(a.length()) { a.getDouble(it) } },
                    note = o.optString("note", "").ifEmpty { null },
                )
            }.getOrNull()

            private fun round(v: Double, by: Int): Double = Math.round(v * by).toDouble() / by
        }
    }

    private val pace = ConsumptionPace()
    /** Whether the pace is measured for Maps (it sends forecasts) or for MG4Link's own figure. */
    private var paceForMaps = false

    override fun enabled(settings: Settings): Boolean = settings.consumptionLearning && settings.batteryForGoogleMaps

    override fun margin(settings: Settings): Double = settings.consumptionMarginPercent / 100.0

    override fun live(): Float = if (paceForMaps) pace.correction.toFloat() else 1f

    /** Estimated with the model sent without the learning: each part brought back by what it held. */
    override fun gapWithout(result: ConsumptionTrip.Result, offsets: DoubleArray, capacityWh: Int): Double? {
        val w = result.whole ?: return null
        val shift = (0 until ConsumptionLearner.N).sumOf { w.h[it] * (ConsumptionLearner.TODAY[it] - offsets[it]) }
        return (w.predictedWh * exp(shift) - w.realWh) / capacityWh * 100
    }

    override fun onReset() = pace.reset()

    /**
     * Every second from the energy reporter while a phone is connected: the driver's pace on fast
     * roads, against the time to arrival of the app guiding. For Maps when it sends forecasts, with
     * this learning's usual pace; else for MG4Link's own figure, with the other apps' learning's
     * ([OwnLearning]). True when the air correction sent to Maps changed (the model is to be sent
     * again); MG4Link's own figure reads its correction from [ownLive].
     */
    fun paceTick(context: Context, nowMs: Long): Boolean {
        val settings = App.provide(context).settings
        val maps = MapsEnergyForecast.current(nowMs) != null
        val own = if (maps) null else OwnLearning.paceInputs(context)
        val on = if (maps) enabled(settings) else own!!.on
        if (!on) return synchronized(this) {
            val wasMaps = paceForMaps
            paceForMaps = maps
            pace.tick(nowMs, null, null, null, 0.0, false) && wasMaps
        }
        val speed = runCatching { EVHardware.getVehicleSpeedKmh() }.getOrNull()
        val leftS = ArrivalBattery.remainingSeconds(nowMs)
        val leftM = ArrivalBattery.remaining(nowMs)
        val gap = ArrivalBattery.guiding()
        synchronized(this) {
            val s = state(context)
            val habit = if (maps) s.paceHabit else own!!.habit
            val apply = if (maps) !s.observing && !s.check && !Mg4MapsEnergyModel.test.active else own!!.apply
            // Another app took over, or Maps did: each one's correction starts again from its own habit.
            var dropped = false
            if (maps != paceForMaps) {
                dropped = paceForMaps && pace.correction != 1.0
                pace.reset()
                paceForMaps = maps
            }
            val changed = pace.tick(nowMs, speed, leftS, leftM, habit, apply, gap)
            return (changed && maps) || dropped
        }
    }

    /** The live air correction for MG4Link's own figure: 1 while Maps sends forecasts. */
    @Synchronized
    fun ownLive(): Float = if (paceForMaps) 1f else pace.correction.toFloat()

    /** The pace measured since the last call (pace² × s, s), for the trip under way. */
    @Synchronized
    fun drainPace(): Pair<Double, Double> = pace.drain()

    /**
     * The pace over the last minutes of fast road (null when not measured) and its air correction,
     * for Maps' figure ([maps]) or MG4Link's own: nothing while the other one is guided.
     */
    @Synchronized
    fun paceNow(maps: Boolean = true): Pair<Double?, Double> =
        if (maps == paceForMaps) pace.pace() to pace.correction else null to 1.0

    /** For the tests: forgets what is in memory, as a restart of the app. */
    @Synchronized
    override fun forget() {
        super.forget()
        pace.reset()
        pace.drain()
        paceForMaps = false
    }
}
