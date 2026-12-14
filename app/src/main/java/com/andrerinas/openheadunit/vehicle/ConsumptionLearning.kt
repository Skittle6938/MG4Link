package com.andrerinas.openheadunit.vehicle

import android.content.Context
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.hud.ArrivalBattery
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.Settings
import com.evsuite.hardware.EVHardware
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp

/**
 * The consumption learning (study of 13 Dec 2026): corrections of the model sent to Google Maps,
 * learned from Maps' own forecasts on guided trips against the battery really used, one set for
 * the car whatever the phone. Off by default; the first [ConsumptionLearner.WARMUP] trips are only
 * observed, and until then, or while test values are on, Maps gets exactly what it gets without it.
 *
 * Keeps its state and a journal of the last [JOURNAL_SIZE] trips in files of its own (never in the
 * settings), written once per trip end. Trips come from [TripRecorder], which records them while
 * the learning is on even when trips aren't kept.
 */
object ConsumptionLearning {
    private const val TAG = "MG4Link"
    private const val DIR = "consumption"
    private const val STATE = "state.json"
    private const val JOURNAL = "journal.json"
    const val JOURNAL_SIZE = 100

    /** The capacity sent to Maps moved this much: the corrections are kept, their uncertainty reopened. */
    const val CAPACITY_CHANGE = 0.02

    /** The trips the screen's accuracy is worked out over. */
    const val ACCURACY_TRIPS = 20

    /** What the trip header holds about the learning when the trip started. */
    const val HEADER = "learning"
    const val TEST_VALUES = "testValues"

    /** Before this, the head unit's clock is not set yet (it boots at 2019): no date is kept. */
    private const val CLOCK_SET_MS = 1_767_225_600_000L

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

    private var state: ConsumptionLearner.State? = null
    private var journal: MutableList<Entry>? = null
    private val pace = ConsumptionPace()
    /** For the next trip of the journal: the state was set aside unreadable. */
    private var pendingNote: String? = null

    private fun dir(context: Context) = File(context.filesDir, DIR).apply { mkdirs() }

    private fun enabled(settings: Settings): Boolean = settings.consumptionLearning && settings.batteryForGoogleMaps

    private fun margin(settings: Settings): Double = settings.consumptionMarginPercent / 100.0

    private fun state(context: Context): ConsumptionLearner.State {
        state?.let { return it }
        val file = File(dir(context), STATE)
        val damaged = file.exists()
        val read = read(file, "state") { ConsumptionLearner.fromJson(JSONObject(it)) }
        if (read == null && damaged) pendingNote = Note.UNREADABLE
        val loaded = read ?: ConsumptionLearner.State()
        if (loaded.base != ConsumptionLearner.BASE_VERSION) {
            // The model the corrections applied to changed: they start again, the pace habit kept.
            AppLog.i("$TAG consumption learning: base model ${loaded.base} -> ${ConsumptionLearner.BASE_VERSION}, starting again")
            restart(loaded)
            loaded.base = ConsumptionLearner.BASE_VERSION
            loaded.stamp++
        }
        state = loaded
        return loaded
    }

    private fun journal(context: Context): MutableList<Entry> {
        journal?.let { return it }
        val read = read(File(dir(context), JOURNAL), "journal") { text ->
            val a = JSONArray(text)
            (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(Entry::fromJson) }
        }
        return (read ?: emptyList()).takeLast(JOURNAL_SIZE).toMutableList().also { journal = it }
    }

    /**
     * [file] read by [parse]; else the copy [write] leaves when the power was cut before it was put
     * in place. A file that can't be read is set aside (.bad) rather than written over: what was
     * learned can still be looked at.
     */
    private fun <T : Any> read(file: File, what: String, parse: (String) -> T?): T? {
        fun from(f: File): T? = if (f.exists()) runCatching { parse(f.readText()) }.getOrNull() else null
        from(file)?.let { return it }
        if (file.exists()) {
            val aside = File(file.parentFile, "${file.name}.bad")
            aside.delete()
            val moved = file.renameTo(aside)
            AppLog.w("$TAG consumption learning: unreadable $what${if (moved) " set aside" else ""}, starting again")
        }
        return from(File(file.parentFile, "${file.name}.tmp"))?.also { AppLog.i("$TAG consumption learning: $what read from its copy") }
    }

    /**
     * The corrections back to ×1 and their uncertainty to the start's; the counts and the journal
     * with them, whose trips were another version's or another model's (its accuracy and the export
     * start again too).
     */
    private fun restart(s: ConsumptionLearner.State) {
        s.theta.fill(0.0)
        ConsumptionLearner.reopen(s)
        s.learned = 0
        s.informed.fill(0)
        s.rejected = 0
        s.km = 0.0
        s.fastKm = 0.0
        s.tempMin = null
        s.tempMax = null
        s.lastDay = null
        s.otherVariant = null
        s.frozen = false
        s.check = false
        journal = mutableListOf()
    }

    /**
     * Written whole and flushed to the disk, then put in place: a car switched off meanwhile leaves
     * the old file, never an empty one (months of learning are in it).
     */
    private fun write(file: File, text: String) {
        val temp = File(file.parentFile, "${file.name}.tmp")
        java.io.FileOutputStream(temp).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            runCatching { out.fd.sync() }
        }
        if (!temp.renameTo(file)) {
            file.delete()
            temp.renameTo(file)
        }
    }

    private fun save(context: Context) {
        runCatching {
            state?.let { write(File(dir(context), STATE), ConsumptionLearner.toJson(it).toString()) }
            journal?.let { j -> write(File(dir(context), JOURNAL), JSONArray().also { a -> j.forEach { a.put(it.toJson()) } }.toString()) }
        }.onFailure { AppLog.w("$TAG consumption learning not saved: ${it.message}") }
    }

    /** What is applied now: the learned corrections, or null for the model sent without the learning. */
    private fun appliedTheta(context: Context, settings: Settings): DoubleArray? {
        if (!enabled(settings) || Mg4MapsEnergyModel.test.active) return null
        val s = state(context)
        return if (s.observing || s.check) null else s.theta.copyOf()
    }

    /**
     * The corrections for the model sent to Maps now, with the start reserve's in
     * [Mg4MapsEnergyModel.Learned.reserve]; null to send the model without the learning.
     */
    @Synchronized
    fun learned(context: Context): Mg4MapsEnergyModel.Learned? {
        val settings = App.provide(context).settings
        val theta = appliedTheta(context, settings) ?: return null
        val m = margin(settings)
        val k = theta.map { exp(it).toFloat() }
        return Mg4MapsEnergyModel.Learned(
            rolling = k[ConsumptionLearner.ROLLING], cold = k[ConsumptionLearner.COLD], air = k[ConsumptionLearner.AIR],
            heat = k[ConsumptionLearner.HEAT], cool = k[ConsumptionLearner.COOL], margin = m.toFloat(),
            live = pace.correction.toFloat(), reserve = (k[ConsumptionLearner.RESERVE] * (1 + m)).toFloat(),
        )
    }

    /** The start reserve to hold back from Maps: [baseWh] with the learned correction, when one is sent. */
    fun reserveWh(baseWh: Int, learned: Mg4MapsEnergyModel.Learned?): Int =
        if (learned == null) baseWh else Math.round(baseWh * learned.reserve).coerceAtLeast(0)

    /**
     * For the header of a trip that starts, of the car's [variant]: what will be sent during it.
     * Null with the option off.
     */
    @Synchronized
    fun tripHeader(context: Context, variant: Mg4Variant? = null): JSONObject? {
        val settings = App.provide(context).settings
        if (!enabled(settings)) return null
        val s = state(context)
        val theta = appliedTheta(context, settings)
        val offsets = if (theta != null) ConsumptionLearner.offsets(theta, margin(settings)) else ConsumptionLearner.TODAY
        return JSONObject().apply {
            // Tells the trip from any other, if it is read again after a cut of the power.
            put("trip", java.util.UUID.randomUUID().toString())
            variant?.let { put("variant", it.key) }
            put("stamp", s.stamp)
            put("applied", theta != null)
            put("margin", margin(settings))
            put("offsets", JSONArray().also { a -> offsets.forEach { a.put(it) } })
        }
    }

    /**
     * Every second from the energy reporter while a phone is connected: the driver's pace on fast
     * roads, true when the air correction sent changed (the model is to be sent again).
     */
    fun paceTick(context: Context, nowMs: Long): Boolean {
        val settings = App.provide(context).settings
        if (!enabled(settings)) return synchronized(this) { pace.tick(nowMs, null, null, null, 0.0, false) }
        val speed = runCatching { EVHardware.getVehicleSpeedKmh() }.getOrNull()
        val leftS = ArrivalBattery.remainingSeconds(nowMs)
        val leftM = ArrivalBattery.remaining(nowMs)
        val gap = ArrivalBattery.guiding()
        synchronized(this) {
            val s = state(context)
            val apply = !s.observing && !s.check && !Mg4MapsEnergyModel.test.active
            return pace.tick(nowMs, speed, leftS, leftM, s.paceHabit, apply, gap)
        }
    }

    /** The pace measured since the last call (pace² × s, s), for the trip under way. */
    @Synchronized
    fun drainPace(): Pair<Double, Double> = pace.drain()

    /** The pace over the last minutes of fast road (null when not measured) and the air correction sent. */
    @Synchronized
    fun paceNow(): Pair<Double?, Double> = pace.pace() to pace.correction

    /**
     * A trip ended: what it teaches, if the learning was on all along. True when the corrections
     * sent changed: the model is to be sent again at once, before the next trip's first forecast.
     */
    @Synchronized
    fun onTripEnd(context: Context, trip: TripLog): Boolean = runCatching {
        val settings = App.provide(context).settings
        val before = appliedTheta(context, settings)
        learnFrom(context, trip)
        !before.contentEquals(appliedTheta(context, settings))
    }.onFailure { AppLog.w("$TAG consumption learning failed: ${it.message}") }.getOrDefault(false)

    /** The car's version on [trip]: its key, from the learning's header or else from the trip's label. */
    private fun variantKey(trip: TripLog, header: JSONObject): String? =
        header.optString("variant", "").ifEmpty { null }
            ?: trip.header.optString("version", "").let { label -> Mg4Variant.entries.firstOrNull { it.label == label }?.key }

    private fun learnFrom(context: Context, trip: TripLog) {
        val settings = App.provide(context).settings
        if (!enabled(settings)) return
        // A trip that started before the option, or Maps never forecast: nothing to say.
        val header = trip.header.optJSONObject(HEADER) ?: return
        if (trip.mapsForecasts.isEmpty()) return
        val offsets = header.optJSONArray("offsets")?.takeIf { it.length() == ConsumptionLearner.N }
            ?.let { a -> DoubleArray(a.length()) { a.getDouble(it) } }?.takeIf { o -> o.all { it.isFinite() } } ?: return
        val s = state(context)
        // Read already: the power was cut after its learning, before the trip was put away.
        val id = header.optString("trip", "").ifEmpty { null }
        if (id != null && id == s.lastTrip) return
        val capacityWh = Math.round(trip.header.optDouble("capacitySentKwh", 0.0) * 1000).toInt()
        val variant = variantKey(trip, header)
        var note: String? = pendingNote
        pendingNote = null
        // Another version of the car: once may be a capacity misread at the start, left aside;
        // twice in a row, what was learned does not apply to it.
        val other = s.variant != null && variant != null && variant != s.variant
        val again = other && variant == s.otherVariant
        if (again) {
            restart(s)
            note = Note.VARIANT
        }
        val aside = other && !again
        if (aside) {
            s.otherVariant = variant
        } else {
            s.otherVariant = null
            if (variant != null) s.variant = variant
            // The capacity sent to Maps moved: the corrections partly made up for the old one.
            if (s.capacityWh > 0 && capacityWh > 0 && abs(capacityWh - s.capacityWh) > CAPACITY_CHANGE * s.capacityWh) {
                ConsumptionLearner.reopen(s)
                if (note == null) note = Note.CAPACITY
            }
            if (capacityWh > 0) s.capacityWh = capacityWh
        }
        val changed = header.optInt("stamp", Int.MIN_VALUE) != s.stamp
        val result = ConsumptionTrip.measure(trip, offsets, capacityWh, trip.header.optBoolean(TEST_VALUES))
        var update: ConsumptionLearner.Update? = null
        val outcome = when {
            aside -> Outcome.OTHER_VERSION
            changed -> Outcome.CHANGED
            result.skip != null -> result.skip.name.lowercase(Locale.US)
            s.frozen -> Outcome.FROZEN
            else -> {
                val u = ConsumptionLearner.learn(s, result.measurements, offsets, capacityWh, trip.header.optBoolean("precisePercent", true))
                update = u
                if (u.used) {
                    s.km += result.km
                    s.fastKm += result.km * result.fastShare.coerceIn(0.0, 1.0)
                    result.tempC?.takeIf { it.isFinite() && it in -60.0..70.0 }?.let { t ->
                        s.tempMin = minOf(s.tempMin ?: t, t)
                        s.tempMax = maxOf(s.tempMax ?: t, t)
                    }
                    today()?.let { s.lastDay = it }
                }
                when {
                    !u.used -> Outcome.OUTLIER
                    u.half -> Outcome.HALF
                    else -> Outcome.LEARNED
                }
            }
        }
        // The usual pace on fast roads, from any guided trip of this car.
        if (!s.frozen && !changed && !aside) {
            val habit = ConsumptionPace.habit(s.paceHabit, s.paceTrips, trip.totals.pace2S, trip.totals.paceS)
            if (habit != s.paceHabit) {
                s.paceHabit = habit
                s.paceTrips++
            }
        }
        val whole = result.whole?.takeIf { result.skip == null && capacityWh > 0 }
        val gap = whole?.let { (it.predictedWh - it.realWh) / capacityWh * 100 }
        val without = whole?.let { w ->
            val shift = (0 until ConsumptionLearner.N).sumOf { w.h[it] * (ConsumptionLearner.TODAY[it] - offsets[it]) }
            (w.predictedWh * exp(shift) - w.realWh) / capacityWh * 100
        }
        val entry = Entry(today(), result.km, result.fastShare, result.tempC, result.heated, result.cooled, outcome,
            if (update != null) result.measurements.size else 0, gap, without, update?.delta, note)
        val j = journal(context)
        j += entry
        while (j.size > JOURNAL_SIZE) j.removeAt(0)
        if (id != null) s.lastTrip = id
        save(context)
        AppLog.i("$TAG consumption learning: %.1f km, %s%s, Maps gap %s%%, k=%s ±%s, learned %d%s".format(Locale.US,
            result.km, outcome, if (update != null) " (${result.measurements.size} measurements)" else "",
            gap?.let { "%+.1f".format(Locale.US, it) } ?: "-",
            s.theta.joinToString(",", "[", "]") { "%.3f".format(Locale.US, exp(it)) },
            (0 until ConsumptionLearner.N).joinToString(",", "[", "]") { "%.3f".format(Locale.US, s.sigma(it)) },
            s.learned, if (s.check) ", to check" else ""))
    }

    private fun today(): String? {
        val now = System.currentTimeMillis()
        return if (now < CLOCK_SET_MS) null else SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(now))
    }

    /** For the screen: a copy of the state. */
    @Synchronized
    fun snapshot(context: Context): ConsumptionLearner.State = state(context).copy()

    /** For the screen: the journal, oldest first. */
    @Synchronized
    fun entries(context: Context): List<Entry> = journal(context).toList()

    /** For the export: a copy of the state and the journal, read together. */
    @Synchronized
    fun both(context: Context): Pair<ConsumptionLearner.State, List<Entry>> = state(context).copy() to journal(context).toList()

    /**
     * Maps' mean gap at arrival over the last [ACCURACY_TRIPS] trips measured, and the same
     * estimated without the learning; null before any.
     */
    fun accuracy(entries: List<Entry>): Pair<Double, Double?>? {
        val counted = entries.filter { it.gapPercent != null && it.outcome in COUNTED }.takeLast(ACCURACY_TRIPS)
        if (counted.isEmpty()) return null
        val without = counted.mapNotNull { it.gapWithoutPercent }
        return counted.map { it.gapPercent!! }.average() to without.takeIf { it.size == counted.size }?.average()
    }

    /** Keeps the corrections as they are, learning nothing more, or learns again. */
    @Synchronized
    fun freeze(context: Context, frozen: Boolean) {
        val s = state(context)
        if (s.check) return
        s.frozen = frozen
        save(context)
    }

    /** Everything back to ×1, the journal and the pace habit erased. */
    @Synchronized
    fun reset(context: Context) {
        val stamp = state(context).stamp + 1
        state = ConsumptionLearner.State(stamp = stamp)
        journal = mutableListOf()
        pace.reset()
        save(context)
        AppLog.i("$TAG consumption learning reset")
    }

    /**
     * The option or the margin ([margin]) changed: what is sent changes, so a trip under way teaches
     * nothing. The margin changes nothing while the corrections are not sent (the first trips, a
     * check). The model is sent again by the caller.
     */
    @Synchronized
    fun onSettingsChanged(context: Context, margin: Boolean = false) {
        if (margin && appliedTheta(context, App.provide(context).settings) == null) return
        state(context).stamp++
        save(context)
    }

    /** For the tests: forgets what is in memory, as a restart of the app. */
    @Synchronized
    internal fun forget() {
        state = null
        journal = null
        pendingNote = null
        pace.reset()
        pace.drain()
    }
}
