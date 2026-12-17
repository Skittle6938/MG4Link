package com.andrerinas.openheadunit.vehicle

import android.content.Context
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.Settings
import com.andrerinas.openheadunit.vehicle.ConsumptionLearning.Entry
import com.andrerinas.openheadunit.vehicle.ConsumptionLearning.Note
import com.andrerinas.openheadunit.vehicle.ConsumptionLearning.Outcome
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp

/**
 * A consumption learning: six corrections of the model ([ConsumptionLearner]) learned from guided
 * trips against the battery really used, one set for the car whatever the phone, kept with a
 * journal of the last [ConsumptionLearning.JOURNAL_SIZE] trips in files of its own (never in the
 * settings), written once per trip end. The first [ConsumptionLearner.WARMUP] trips are only
 * observed; until then, or while test values are on, the model is exactly the one without it.
 *
 * Two of them, kept apart (#114): [ConsumptionLearning] for the model sent to Google Maps, from
 * Maps' own forecasts, and [OwnLearning] for MG4Link's own figure while another app guides ([own]),
 * from the model replayed on how the car was really driven.
 */
abstract class GuidedLearning(
    private val stateFile: String,
    private val journalFile: String,
    /** The key of the trip header's part about this learning. */
    private val headerKey: String,
    /** For the log. */
    private val name: String,
    /** For the log: whose figure the gap at arrival is. */
    private val gapLabel: String,
    /** MG4Link's own forecasts, made while another app guided, rather than Maps'. */
    private val own: Boolean,
) {
    protected var state: ConsumptionLearner.State? = null
    private var journal: MutableList<Entry>? = null
    /** For the next trip of the journal: the state was set aside unreadable. */
    private var pendingNote: String? = null

    protected abstract fun enabled(settings: Settings): Boolean

    protected abstract fun margin(settings: Settings): Double

    /** The live air correction (the pace) to go with the learned model. */
    protected abstract fun live(): Float

    /** The gap at arrival without the learning, % of [capacityWh]; null when not known. */
    protected abstract fun gapWithout(result: ConsumptionTrip.Result, offsets: DoubleArray, capacityWh: Int): Double?

    /** What else this learning keeps in its state's file. */
    protected open fun extraToJson(json: JSONObject) {}

    /** Read back from the state's file; null when it could not be read. */
    protected open fun extraFromJson(json: JSONObject?) {}

    /** What else it learned, back to the start (a reset, another version of the car, another base model). */
    protected open fun restartExtra() {}

    /** What else a trip it learned from teaches ([result]). */
    protected open fun learnExtra(result: ConsumptionTrip.Result) {}

    /** A reset, besides the corrections and the journal. */
    protected open fun onReset() {}

    internal fun dir(context: Context) = File(context.filesDir, DIR).apply { mkdirs() }

    protected fun state(context: Context): ConsumptionLearner.State {
        state?.let { return it }
        val file = File(dir(context), stateFile)
        val damaged = file.exists()
        val read = read(file, "state") { text ->
            val json = JSONObject(text)
            ConsumptionLearner.fromJson(json)?.let { it to json }
        }
        if (read == null && damaged) pendingNote = Note.UNREADABLE
        val loaded = read?.first ?: ConsumptionLearner.State()
        extraFromJson(read?.second)
        if (loaded.base != ConsumptionLearner.BASE_VERSION) {
            // The model the corrections applied to changed: they start again, the pace habit kept.
            AppLog.i("$TAG $name: base model ${loaded.base} -> ${ConsumptionLearner.BASE_VERSION}, starting again")
            restart(loaded)
            loaded.base = ConsumptionLearner.BASE_VERSION
            loaded.stamp++
        }
        state = loaded
        return loaded
    }

    private fun journal(context: Context): MutableList<Entry> {
        journal?.let { return it }
        val read = read(File(dir(context), journalFile), "journal") { text ->
            val a = JSONArray(text)
            (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(Entry::fromJson) }
        }
        return (read ?: emptyList()).takeLast(ConsumptionLearning.JOURNAL_SIZE).toMutableList().also { journal = it }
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
            AppLog.w("$TAG $name: unreadable $what${if (moved) " set aside" else ""}, starting again")
        }
        return from(File(file.parentFile, "${file.name}.tmp"))?.also { AppLog.i("$TAG $name: $what read from its copy") }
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
        restartExtra()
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

    protected fun save(context: Context) {
        runCatching {
            state?.let { write(File(dir(context), stateFile), ConsumptionLearner.toJson(it).also(::extraToJson).toString()) }
            journal?.let { j -> write(File(dir(context), journalFile), JSONArray().also { a -> j.forEach { a.put(it.toJson()) } }.toString()) }
        }.onFailure { AppLog.w("$TAG $name not saved: ${it.message}") }
    }

    /** What is applied now: the learned corrections, or null for the model without the learning. */
    protected fun appliedTheta(context: Context, settings: Settings): DoubleArray? {
        if (!enabled(settings) || Mg4MapsEnergyModel.test.active) return null
        val s = state(context)
        return if (s.observing || s.check) null else s.theta.copyOf()
    }

    /**
     * The corrections for the model now, with the start reserve's in
     * [Mg4MapsEnergyModel.Learned.reserve]; null for the model without the learning.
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
            live = live(), reserve = (k[ConsumptionLearner.RESERVE] * (1 + m)).toFloat(),
        )
    }

    /** The start reserve to hold back: [baseWh] with the learned correction, when one is applied. */
    fun reserveWh(baseWh: Int, learned: Mg4MapsEnergyModel.Learned?): Int =
        if (learned == null) baseWh else Math.round(baseWh * learned.reserve).coerceAtLeast(0)

    /**
     * For the header of a trip that starts, of the car's [variant]: what will be applied during it.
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
     * A trip ended: what it teaches, if the learning was on all along. True when the corrections
     * applied changed: for Maps, the model is to be sent again at once, before the next trip's first
     * forecast.
     */
    @Synchronized
    fun onTripEnd(context: Context, trip: TripLog): Boolean = runCatching {
        val settings = App.provide(context).settings
        val before = appliedTheta(context, settings)
        learnFrom(context, trip)
        !before.contentEquals(appliedTheta(context, settings))
    }.onFailure { AppLog.w("$TAG $name failed: ${it.message}") }.getOrDefault(false)

    /** The car's version on [trip]: its key, from the learning's header or else from the trip's label. */
    private fun variantKey(trip: TripLog, header: JSONObject): String? =
        header.optString("variant", "").ifEmpty { null }
            ?: trip.header.optString("version", "").let { label -> Mg4Variant.entries.firstOrNull { it.label == label }?.key }

    /**
     * Whether [trip] is this learning's: Maps' forecasts for Maps'; MG4Link's own all along, Maps
     * having sent none, for the other apps'.
     */
    private fun owns(trip: TripLog): Boolean =
        if (own) trip.mapsForecasts.any { trip.isOwn(it) } && trip.mapsForecasts.none { !trip.isOwn(it) }
        else trip.mapsForecasts.any { !trip.isOwn(it) }

    private fun learnFrom(context: Context, trip: TripLog) {
        val settings = App.provide(context).settings
        if (!enabled(settings)) return
        // A trip that started before the option, or another learning's: nothing to say.
        val header = trip.header.optJSONObject(headerKey) ?: return
        if (!owns(trip)) return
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
            // The capacity sent moved: the corrections partly made up for the old one.
            if (s.capacityWh > 0 && capacityWh > 0 && abs(capacityWh - s.capacityWh) > ConsumptionLearning.CAPACITY_CHANGE * s.capacityWh) {
                ConsumptionLearner.reopen(s)
                if (note == null) note = Note.CAPACITY
            }
            if (capacityWh > 0) s.capacityWh = capacityWh
        }
        val changed = header.optInt("stamp", Int.MIN_VALUE) != s.stamp
        val result = ConsumptionTrip.measure(trip, offsets, capacityWh, trip.header.optBoolean(ConsumptionLearning.TEST_VALUES), own)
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
                    learnExtra(result)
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
        val without = whole?.let { gapWithout(result, offsets, capacityWh) }
        val entry = Entry(today(), result.km, result.fastShare, result.tempC, result.heated, result.cooled, outcome,
            if (update != null) result.measurements.size else 0, gap, without, update?.delta, note)
        val j = journal(context)
        j += entry
        while (j.size > ConsumptionLearning.JOURNAL_SIZE) j.removeAt(0)
        if (id != null) s.lastTrip = id
        save(context)
        AppLog.i("$TAG $name: %.1f km, %s%s, $gapLabel gap %s%%, k=%s ±%s, learned %d%s".format(Locale.US,
            result.km, outcome, if (update != null) " (${result.measurements.size} measurements)" else "",
            gap?.let { "%+.1f".format(Locale.US, it) } ?: "-",
            s.theta.joinToString(",", "[", "]") { "%.3f".format(Locale.US, exp(it)) },
            (0 until ConsumptionLearner.N).joinToString(",", "[", "]") { "%.3f".format(Locale.US, s.sigma(it)) },
            s.learned, if (s.check) ", to check" else ""))
    }

    internal fun today(): String? {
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
     * The mean gap at arrival over the last [ConsumptionLearning.ACCURACY_TRIPS] trips measured, and
     * the same without the learning; null before any.
     */
    fun accuracy(entries: List<Entry>): Pair<Double, Double?>? {
        val counted = entries.filter { it.gapPercent != null && it.outcome in ConsumptionLearning.COUNTED }
            .takeLast(ConsumptionLearning.ACCURACY_TRIPS)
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
        restartExtra()
        onReset()
        save(context)
        AppLog.i("$TAG $name reset")
    }

    /**
     * The option or the margin ([margin]) changed: what is applied changes, so a trip under way
     * teaches nothing. The margin changes nothing while the corrections are not applied (the first
     * trips, a check). For Maps, the model is sent again by the caller.
     */
    @Synchronized
    fun onSettingsChanged(context: Context, margin: Boolean = false) {
        if (margin && appliedTheta(context, App.provide(context).settings) == null) return
        state(context).stamp++
        save(context)
    }

    /** For a backup of MG4Link's configuration: the state's file and the journal, as they are written. */
    @Synchronized
    fun backup(context: Context): JSONObject = JSONObject()
        .put("state", ConsumptionLearner.toJson(state(context)).also(::extraToJson))
        .put("journal", JSONArray().also { a -> journal(context).forEach { a.put(it.toJson()) } })

    /** Whether [restore] can read [json]: a backup is checked whole before any of it is put back. */
    fun readable(json: JSONObject?): Boolean =
        json?.optJSONObject("state")?.let { ConsumptionLearner.fromJson(it) != null } ?: true

    /**
     * What a backup held ([json], from [backup]) in place of what is learned now; null for nothing
     * learned. Its stamp is moved past the current one: a trip under way teaches nothing. False, and
     * nothing changed, when its state can't be read.
     */
    @Synchronized
    fun restore(context: Context, json: JSONObject?): Boolean {
        val stamp = state(context).stamp + 1
        val saved = json?.optJSONObject("state")
        val restored = if (saved == null) ConsumptionLearner.State() else ConsumptionLearner.fromJson(saved) ?: return false
        val entries = json?.optJSONArray("journal")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(Entry::fromJson) } }
            .orEmpty().takeLast(ConsumptionLearning.JOURNAL_SIZE)
        val text = JSONObject((saved ?: ConsumptionLearner.toJson(restored)).toString())
            .put("stamp", maxOf(stamp, restored.stamp + 1)).toString()
        runCatching {
            write(File(dir(context), stateFile), text)
            write(File(dir(context), journalFile), JSONArray().also { a -> entries.forEach { a.put(it.toJson()) } }.toString())
        }.onFailure {
            AppLog.w("$TAG $name not restored: ${it.message}")
            return false
        }
        // Read again from the files, as at a start of the app.
        state = null
        journal = null
        pendingNote = null
        restartExtra()
        val s = state(context)
        AppLog.i("$TAG $name restored from a backup: ${s.learned} trips learned, ${entries.size} in the journal")
        return true
    }

    /** For the tests: forgets what is in memory, as a restart of the app. */
    @Synchronized
    internal open fun forget() {
        state = null
        journal = null
        pendingNote = null
        restartExtra()
    }

    private companion object {
        const val TAG = "MG4Link"
        const val DIR = "consumption"

        /** Before this, the head unit's clock is not set yet (it boots at 2019): no date is kept. */
        const val CLOCK_SET_MS = 1_767_225_600_000L
    }
}
