package com.andrerinas.openheadunit.utils

import android.content.Context
import android.content.SharedPreferences
import com.andrerinas.openheadunit.BuildConfig
import com.andrerinas.openheadunit.vehicle.BatteryCapacityMeter
import com.andrerinas.openheadunit.vehicle.ConsumptionLearning
import com.andrerinas.openheadunit.vehicle.OwnLearning
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * MG4Link's configuration in one file on a USB stick, to put back after MG4Link was uninstalled or
 * the head unit was reset: the settings with each phone's own (#90), and what MG4Link learned of the
 * car (the two consumption learnings, the battery's capacity measurements, what it found out about
 * the head unit's Wi-Fi). Not the trips recorded, nor what only holds for this install: caches, the
 * last place, the first-run steps.
 *
 * The file, mg4link_backup_<date>_<time>.json, goes to the stick's root, else MG4Link's own folder
 * on it. Restoring puts back the settings, what was learned, or both, in place of what is there: a
 * setting the backup does not hold goes back to its default.
 */
object ConfigBackup {
    /** The file's layout; a backup of a later one is not read. */
    const val FORMAT = 1
    const val PREFIX = "mg4link_backup_"
    private const val SUFFIX = ".json"
    private const val APP = "MG4Link"
    /** A backup is a few hundred KB at most: anything far bigger is not one. */
    private const val MAX_BYTES = 4L shl 20

    private const val PHONES = "phone_profiles"
    private const val IDENTITY = "phone_identity"

    enum class Part { SETTINGS, LEARNED }

    /** What a backup holds, for the screen: when, from which version, how much. */
    data class Summary(
        val savedAt: Long,
        val version: String,
        /** Made by a later MG4Link, whose file this one can't read. */
        val newer: Boolean,
        val settings: Int,
        val phones: Int,
        val mapsTrips: Int,
        val otherTrips: Int,
        val capacitySamples: Int,
    )

    /** A backup found on the stick. */
    class Found(val file: File, val json: JSONObject, val summary: Summary)

    /** Settings never saved: only true of this install, or private and found again by itself. */
    private val NEVER = setOf(
        "last-loc-latitude", "last-loc-longitude",
        "cached-surface-width", "cached-surface-height", "cached-surface-settings-hash",
        "has-accepted-disclaimer", "has-completed-setup-wizard", "onboarding-version",
        "tutorial-shown", "gesture_hint_shown", "pending-renderer-confirm", "video-test-options-retired",
    )

    /** Settings found out on the car rather than chosen: put back with [Part.LEARNED]. */
    private val LEARNED_KEYS = setOf(
        "native-aa-server-failures", "hotspot-teardown-proven-unsafe", "wifi-shared-channel", "wifi-auto-channel",
    )

    fun fileName(nowMs: Long): String =
        PREFIX + SimpleDateFormat("yyyy-MM-dd_HHmm", Locale.US).format(Date(nowMs)) + SUFFIX

    private fun prefs(context: Context, name: String): SharedPreferences =
        context.applicationContext.getSharedPreferences(name, Context.MODE_PRIVATE)

    /** The backup of everything now. */
    fun create(context: Context, nowMs: Long = System.currentTimeMillis()): JSONObject = JSONObject()
        .put("app", APP)
        .put("format", FORMAT)
        .put("version", BuildConfig.VERSION_NAME)
        .put("savedAt", nowMs)
        .put("settings", toJson(prefs(context, Settings.PREFS_NAME).all.filterKeys { it !in NEVER }))
        .put("phones", toJson(prefs(context, PHONES).all))
        .put("phoneIdentity", toJson(prefs(context, IDENTITY).all))
        .put("learned", JSONObject()
            .put("maps", ConsumptionLearning.backup(context))
            .put("otherApps", OwnLearning.backup(context))
            .put("batteryCapacity", BatteryCapacityMeter.backup(context)))

    /** Writes the backup on the stick: the file, or null without a stick or when none took it. */
    fun save(context: Context, nowMs: Long = System.currentTimeMillis()): File? =
        UsbStickExport.writeToStick(context, fileName(nowMs), create(context, nowMs).toString(1))

    /** The backups on the stick, newest first; files that are not one are left out. */
    fun found(context: Context): List<Found> =
        UsbStickExport.filesOnSticks(context) {
            it.name.startsWith(PREFIX, ignoreCase = true) && it.name.endsWith(SUFFIX, ignoreCase = true) && it.length() in 1..MAX_BYTES
        }.mapNotNull { file ->
            val json = runCatching { JSONObject(file.readText()) }.getOrNull() ?: return@mapNotNull null
            summary(json)?.let { Found(file, json, it) }
        }.sortedByDescending { it.summary.savedAt }

    /** What [json] holds; null when it is not a backup of MG4Link. */
    fun summary(json: JSONObject): Summary? {
        if (json.optString("app") != APP) return null
        val settings = json.optJSONObject("settings") ?: return null
        val learned = json.optJSONObject("learned")
        fun trips(key: String) = learned?.optJSONObject(key)?.optJSONObject("state")?.optInt("learned", 0) ?: 0
        val phones = fromJson(json.optJSONObject("phones")).count { (k, v) -> k.endsWith("/known") && v == true && k != PhoneProfiles.OTHERS + "/known" }
        return Summary(
            savedAt = json.optLong("savedAt", 0L),
            version = json.optString("version", "?"),
            newer = json.optInt("format", 0) > FORMAT,
            settings = fromJson(settings).keys.count { it !in LEARNED_KEYS && it !in NEVER },
            phones = phones,
            mapsTrips = trips("maps"),
            otherTrips = trips("otherApps"),
            capacitySamples = learned?.optJSONArray("batteryCapacity")?.length() ?: 0,
        )
    }

    /** What [restore] did. */
    enum class Outcome {
        /** Not a backup this version can read, or a part asked for can't be read: nothing changed. */
        NOT_READ,
        RESTORED,
        /** Read, but the car did not store all of it (see the log): what it stored stays. */
        PARTLY,
    }

    /**
     * [parts] of the backup [json] in place of what MG4Link has now. A setting it does not hold goes
     * back to its default; what was never saved ([NEVER]) stays as it is. Every part asked for is
     * read before anything changes: a damaged one changes nothing. A value of another type than
     * this version keeps (a backup of a later one) reads safely ([SafePreferences]).
     */
    fun restore(context: Context, json: JSONObject, parts: Set<Part>): Outcome {
        val summary = summary(json) ?: return Outcome.NOT_READ
        if (summary.newer) return Outcome.NOT_READ
        val learned = json.optJSONObject("learned")
        val maps = learned?.optJSONObject("maps")
        val otherApps = learned?.optJSONObject("otherApps")
        val capacity = learned?.optJSONArray("batteryCapacity")
        if (Part.LEARNED in parts && !(ConsumptionLearning.readable(maps) && OwnLearning.readable(otherApps) &&
                BatteryCapacityMeter.readable(capacity))) {
            AppLog.w("ConfigBackup: not restored, what was learned in the backup of ${summary.version} can't be read")
            return Outcome.NOT_READ
        }
        val values = fromJson(json.optJSONObject("settings"))
        fun ours(key: String) = key !in NEVER &&
            (if (key in LEARNED_KEYS) Part.LEARNED in parts else Part.SETTINGS in parts)
        val failed = mutableListOf<String>()
        fun step(what: String, write: () -> Boolean) {
            val stored = runCatching(write).onFailure { AppLog.w("ConfigBackup: $what: ${it.message}") }.getOrDefault(false)
            if (!stored) failed += what
        }
        val withSettings = Part.SETTINGS in parts
        // The session's phone does not take what is put back into its profile.
        if (withSettings) PhoneProfiles.beforeRestore(context)
        try {
            if (withSettings) {
                step("phones") { replace(prefs(context, PHONES), fromJson(json.optJSONObject("phones"))) }
                step("phone identities") { replace(prefs(context, IDENTITY), fromJson(json.optJSONObject("phoneIdentity"))) }
            }
            step("settings") {
                val settings = prefs(context, Settings.PREFS_NAME)
                val editor = settings.edit()
                settings.all.keys.filter(::ours).forEach { editor.remove(it) }
                values.filterKeys(::ours).forEach { (k, v) -> put(editor, k, v) }
                editor.commit()
            }
            if (Part.LEARNED in parts) {
                // Each moves its stamp on: a trip under way teaches nothing.
                step("Maps learning") { ConsumptionLearning.restore(context, maps) }
                step("other apps' learning") { OwnLearning.restore(context, otherApps) }
                step("battery measurements") { BatteryCapacityMeter.restore(context, capacity) }
            } else {
                // What the learnings apply may have changed with the settings: a trip under way teaches nothing.
                step("learning stamps") {
                    ConsumptionLearning.onSettingsChanged(context)
                    OwnLearning.onSettingsChanged(context)
                    true
                }
            }
        } finally {
            // A running session's phone gets its own settings from the profiles put back.
            if (withSettings) runCatching { PhoneProfiles.restored(context) }
                .onFailure { AppLog.w("ConfigBackup: the phone's own settings not applied: ${it.message}") }
        }
        AppLog.i("ConfigBackup: ${parts.joinToString { it.name.lowercase(Locale.US) }} restored from a backup of " +
            "${summary.version} (${values.count { ours(it.key) }} settings)" +
            if (failed.isEmpty()) "" else ", not stored: ${failed.joinToString()}")
        return if (failed.isEmpty()) Outcome.RESTORED else Outcome.PARTLY
    }

    private fun replace(prefs: SharedPreferences, values: Map<String, Any>): Boolean {
        val editor = prefs.edit().clear()
        values.forEach { (k, v) -> put(editor, k, v) }
        return editor.commit()
    }

    private fun put(editor: SharedPreferences.Editor, key: String, value: Any) {
        @Suppress("UNCHECKED_CAST")
        when (value) {
            is Boolean -> editor.putBoolean(key, value)
            is Int -> editor.putInt(key, value)
            is Long -> editor.putLong(key, value)
            is Float -> editor.putFloat(key, value)
            is String -> editor.putString(key, value)
            is Set<*> -> editor.putStringSet(key, value as Set<String>)
        }
    }

    /**
     * Stored values by their type, which JSON alone would lose (an Int and a Long, a Float): one
     * object per type, the keys sorted, readable as they are.
     */
    internal fun toJson(values: Map<String, *>): JSONObject {
        val types = linkedMapOf<String, JSONObject>()
        fun into(type: String) = types.getOrPut(type) { JSONObject() }
        for ((key, value) in values.toSortedMap()) {
            when (value) {
                is Boolean -> into("boolean").put(key, value)
                is Int -> into("int").put(key, value)
                is Long -> into("long").put(key, value)
                is Float -> if (value.isFinite()) into("float").put(key, value.toDouble())
                is String -> into("string").put(key, value)
                is Set<*> -> into("set").put(key, JSONArray(value.filterIsInstance<String>().sorted()))
            }
        }
        return JSONObject().also { json -> types.forEach { (type, o) -> json.put(type, o) } }
    }

    /** Back from [toJson]: a value of the wrong type for its object is left out. */
    internal fun fromJson(json: JSONObject?): Map<String, Any> {
        val out = linkedMapOf<String, Any>()
        if (json == null) return out
        fun each(type: String, read: (JSONObject, String) -> Any?) {
            val o = json.optJSONObject(type) ?: return
            for (key in o.keys()) runCatching { read(o, key) }.getOrNull()?.let { out[key] = it }
        }
        each("boolean") { o, k -> o.get(k) as? Boolean }
        each("int") { o, k -> (o.get(k) as? Number)?.takeIf { it.toDouble() == it.toInt().toDouble() }?.toInt() }
        each("long") { o, k -> (o.get(k) as? Number)?.toLong() }
        each("float") { o, k -> (o.get(k) as? Number)?.toFloat()?.takeIf { it.isFinite() } }
        each("string") { o, k -> o.get(k) as? String }
        each("set") { o, k -> (o.get(k) as? JSONArray)?.let { a -> (0 until a.length()).mapNotNull { a.opt(it) as? String }.toSet() } }
        return out
    }
}
