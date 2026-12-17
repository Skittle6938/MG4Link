package com.andrerinas.openheadunit.vehicle

import android.content.Context
import android.database.ContentObserver
import com.andrerinas.openheadunit.aap.Mg4DashContract
import com.andrerinas.openheadunit.utils.AppLog
import java.util.Locale
import kotlin.math.abs

/**
 * MG4Dash's True SOC, its option (off by default; plan shared by both apps, 17 Dec 2026): the share
 * of the energy really left. The car's own % counts the charge, and the energy behind each % grows
 * with the voltage; MG4Dash learns how they differ as a table of [POINTS] points, the true SOC at
 * the car's 0, 5, ..., 100 %, and publishes it in [Mg4DashContract.GLOBAL_TRUE_SOC].
 *
 * While it is on, every battery level MG4Link shows or sends is in that scale: the energy Google
 * Maps gets and its charging curve, the level for other apps, ABRP, the arrival figures, the trips
 * the learnings read. The car's own % stays for the battery's capacity and type. Anything else (no
 * key, a value that can't be read, another version, "off", MG4Dash missing or disabled): the car's
 * %, as before.
 */
object TrueSoc {
    private const val TAG = "MG4Link"
    const val VERSION = 1
    const val POINTS = 21
    /** The car's % between two points of the table. */
    const val STEP = 5.0
    /**
     * A point moving by more than this during a trip, or the option turned on or off: Maps got its
     * energy in another scale on the way, so the trip teaches the learnings nothing.
     */
    const val MOVE_LIMIT = 2.0

    /** Why the car's own % applies: no key, a value that can't be read, another version, the option off, no MG4Dash. */
    enum class Refusal { ABSENT, UNREADABLE, VERSION, OFF, NO_DASH }

    /** The table read from the key's value [raw]: the true SOC at the car's 0, 5, ..., 100 %. */
    class Table internal constructor(val raw: String, private val points: DoubleArray) {
        /** The car's [carPercent] in the true scale: the line between the table's two points around it. */
        fun shown(carPercent: Double): Double {
            if (carPercent.isNaN()) return carPercent
            val p = carPercent.coerceIn(0.0, 100.0)
            val i = (p / STEP).toInt().coerceAtMost(POINTS - 2)
            val from = points[i]
            return from + (points[i + 1] - from) * (p - i * STEP) / STEP
        }

        /** The true SOC at the car's [index] × [STEP] %. */
        fun point(index: Int): Double = points[index]

        /** Whether [other] has a point more than [MOVE_LIMIT] away from this one's. */
        fun movedMuch(other: Table): Boolean = (0 until POINTS).any { abs(points[it] - other.points[it]) > MOVE_LIMIT }

        override fun toString(): String = points.joinToString(",") { "%.1f".format(Locale.ROOT, it) }
    }

    /** What a value of the key says: its [table], or why there is none ([refusal]). */
    class Reading(val table: Table?, val refusal: Refusal?)

    /**
     * The key's [value] read: a table only for version 1, "on", and 21 numbers written with a
     * decimal point, rising (two equal ones allowed; MG4Dash writes them rising strictly) from 0
     * to 100. A decimal comma splits a number in two: the count is wrong, the value is refused.
     */
    fun parse(value: String?): Reading {
        if (value.isNullOrBlank()) return Reading(null, Refusal.ABSENT)
        val parts = value.split(';')
        val version = parts[0].trim().toIntOrNull() ?: return Reading(null, Refusal.UNREADABLE)
        // Another version may say anything after it.
        if (version != VERSION) return Reading(null, Refusal.VERSION)
        if (parts.size != 3) return Reading(null, Refusal.UNREADABLE)
        when (parts[1].trim().lowercase(Locale.ROOT)) {
            "on" -> Unit
            "off" -> return Reading(null, Refusal.OFF)
            else -> return Reading(null, Refusal.UNREADABLE)
        }
        val numbers = parts[2].split(',')
        if (numbers.size != POINTS) return Reading(null, Refusal.UNREADABLE)
        val points = DoubleArray(POINTS)
        for (i in 0 until POINTS) {
            val n = numbers[i].trim().toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.0..100.0 }
                ?: return Reading(null, Refusal.UNREADABLE)
            if (i > 0 && n < points[i - 1]) return Reading(null, Refusal.UNREADABLE)
            points[i] = n
        }
        if (points[0] != 0.0 || points[POINTS - 1] != 100.0) return Reading(null, Refusal.UNREADABLE)
        return Reading(Table(value, points), null)
    }

    /**
     * Whether going from [from] to [to] changes the scale for a trip under way: the option turned on
     * or off (null being the car's %), or a point moved by more than [MOVE_LIMIT].
     */
    fun changedMuch(from: Table?, to: Table?): Boolean = when {
        from == null || to == null -> (from == null) != (to == null)
        else -> from.movedMuch(to)
    }

    /** The table that applies now; null for the car's own %. */
    @Volatile var table: Table? = null
        private set

    /** Why no table applies; null while one does. */
    @Volatile var refusal: Refusal? = Refusal.ABSENT
        private set

    @Volatile private var watching = false

    /** The car's [carPercent] in the scale MG4Link shows and sends: the true SOC while it applies. */
    fun shown(carPercent: Double): Double = table?.shown(carPercent) ?: carPercent

    /**
     * Reads the key now, then again at each change of it (idempotent). MG4Dash being there is
     * checked again with each read; [Mg4EnergyProvider] reads once a minute too.
     */
    fun watch(context: Context) {
        val app = context.applicationContext ?: context
        if (!watching) synchronized(this) {
            if (!watching) {
                watching = true
                runCatching {
                    app.contentResolver.registerContentObserver(
                        android.provider.Settings.Global.getUriFor(Mg4DashContract.GLOBAL_TRUE_SOC), false,
                        object : ContentObserver(null) {
                            override fun onChange(selfChange: Boolean) {
                                runCatching { refresh(app) }.onFailure { AppLog.w("$TAG True SOC read failed: ${it.message}") }
                            }
                        },
                    )
                }.onFailure { AppLog.w("$TAG True SOC not followed: ${it.message}") }
                refresh(app)
            }
        }
    }

    /**
     * Reads the key and whether MG4Dash is installed and enabled; true when what applies changed,
     * and then the energy figures are made again and Maps gets them at once.
     */
    @Synchronized
    fun refresh(context: Context): Boolean {
        val reading = parse(runCatching {
            android.provider.Settings.Global.getString(context.contentResolver, Mg4DashContract.GLOBAL_TRUE_SOC)
        }.getOrNull())
        val dash = reading.table == null || dashEnabled(context)
        val next = reading.table?.takeIf { dash }
        val before = table
        table = next
        refusal = reading.refusal ?: if (dash) null else Refusal.NO_DASH
        if (before?.raw == next?.raw) return false
        AppLog.i("$TAG True SOC ${describe()}")
        Mg4EnergyProvider.onScaleChanged()
        return true
    }

    /** For the log and the compatibility report: the table that applies, or why the car's % does. */
    fun describe(): String =
        table?.let { "on: $it" } ?: "off, car % (${(refusal ?: Refusal.ABSENT).name.lowercase(Locale.ROOT)})"

    private fun dashEnabled(context: Context): Boolean = runCatching {
        context.packageManager.getApplicationInfo(Mg4DashContract.MG4DASH_PACKAGE, 0).enabled
    }.getOrDefault(false)

    /** For tests: back to the car's %, the key followed again at the next [watch]. */
    @Synchronized
    internal fun forget() {
        table = null
        refusal = Refusal.ABSENT
        watching = false
    }
}
