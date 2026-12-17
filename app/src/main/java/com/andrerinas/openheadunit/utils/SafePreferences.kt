package com.andrerinas.openheadunit.utils

import android.content.SharedPreferences
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Stored settings that read without an error whatever type a value was kept with. Such a value
 * comes from a configuration backup made by a later MG4Link (ConfigBackup), or from a file edited
 * by hand; read as it is, it would stop MG4Link at every start. A number kept as another kind of
 * number is converted (a whole number read as a decimal one, or the other way round, rounded); any
 * other value of the wrong type reads as the default asked for. Writing, listening and [getAll]
 * are [raw]'s own.
 */
class SafePreferences private constructor(val raw: SharedPreferences) : SharedPreferences by raw {

    override fun getInt(key: String?, defValue: Int): Int = try {
        raw.getInt(key, defValue)
    } catch (_: ClassCastException) {
        when (val value = stored(key)) {
            is Long -> value.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
            is Float -> if (value.isFinite()) value.roundToInt() else defValue
            else -> defValue
        }
    }

    override fun getLong(key: String?, defValue: Long): Long = try {
        raw.getLong(key, defValue)
    } catch (_: ClassCastException) {
        when (val value = stored(key)) {
            is Int -> value.toLong()
            is Float -> if (value.isFinite()) value.roundToLong() else defValue
            else -> defValue
        }
    }

    override fun getFloat(key: String?, defValue: Float): Float = try {
        raw.getFloat(key, defValue)
    } catch (_: ClassCastException) {
        when (val value = stored(key)) {
            is Int -> value.toFloat()
            is Long -> value.toFloat()
            else -> defValue
        }
    }

    override fun getBoolean(key: String?, defValue: Boolean): Boolean = try {
        raw.getBoolean(key, defValue)
    } catch (_: ClassCastException) {
        defValue
    }

    override fun getString(key: String?, defValue: String?): String? = try {
        raw.getString(key, defValue)
    } catch (_: ClassCastException) {
        defValue
    }

    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = try {
        raw.getStringSet(key, defValues)
    } catch (_: ClassCastException) {
        defValues
    }

    /** Only after a value did not read: [getAll] copies every setting. */
    private fun stored(key: String?): Any? = raw.all[key]

    companion object {
        /** [prefs] read safely; ones already are returned as they are. */
        fun of(prefs: SharedPreferences): SafePreferences = prefs as? SafePreferences ?: SafePreferences(prefs)
    }
}
