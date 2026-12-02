package com.andrerinas.openheadunit.utils

import android.content.Context
import android.content.SharedPreferences

/**
 * Display settings kept for each phone (#90), when [Settings.phoneProfiles] is on: two drivers
 * sharing the car each get their own full screen or top bar, interface size, night mode and extra
 * map. Sound and connection settings stay the car's.
 *
 * The phone is known from its service discovery request, before the screen is declared to it: its
 * profile is copied into the settings then, so the session starts with it and no reconnection is
 * needed. A phone seen for the first time starts from the settings as they are. While its session
 * runs, every change of a display setting is copied back into its profile.
 */
object PhoneProfiles {
    private const val PREFS = "phone_profiles"

    /** The display settings a profile holds, by their key in [Settings.PREFS_NAME]. */
    val KEYS: Set<String> = setOf(
        "fullscreen-mode",            // full screen or the car's top bar (two-finger swipe)
        Settings.KEY_DPI_PIXEL_DENSITY, // interface size
        "night-mode",
        "extra-map",
        "map-theme",
        "cluster-map-dpi",
        "tile-map-dpi",
        "cluster-arrival-battery",
        "cluster-edge-fade",
        "cluster-media",
        "car-pulldown-over-aa",
    )

    @Volatile private var active: String? = null
    private var watched: SharedPreferences? = null

    /** Kept here: SharedPreferences only holds its listeners weakly. */
    private val mirror = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        val id = active ?: return@OnSharedPreferenceChangeListener
        if (key != null && key in KEYS) store(watched ?: return@OnSharedPreferenceChangeListener, prefs, id, key)
    }

    /**
     * Which profile a phone gets: its per-phone instance id when it sends one, else its own name; a
     * phone that only calls itself "Android" gets none and keeps the car's settings.
     */
    fun profileId(instanceId: String?, phoneName: String?, deviceName: String?): String? = when {
        !instanceId.isNullOrBlank() -> "id:$instanceId"
        !BluetoothHelper.isGenericPhoneName(phoneName) -> "name:${phoneName!!.trim()}"
        !BluetoothHelper.isGenericPhoneName(deviceName) -> "name:${deviceName!!.trim()}"
        else -> null
    }

    /** A phone's session starts: its profile goes into the settings, or the settings into its new profile. */
    @Synchronized
    fun sessionStarted(context: Context, id: String?) {
        stopWatching(context)
        val settings = context.getSharedPreferences(Settings.PREFS_NAME, Context.MODE_PRIVATE)
        if (id == null || !settings.getBoolean(Settings.KEY_PHONE_PROFILES, false)) return
        val profiles = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (profiles.getBoolean("$id/known", false)) {
            apply(profiles, settings, id)
            AppLog.i("PhoneProfiles: this phone's display settings applied (#90)")
        } else {
            val edit = profiles.edit().putBoolean("$id/known", true)
            KEYS.forEach { key -> copy(settings, edit, key, "$id/$key") }
            edit.apply()
            AppLog.i("PhoneProfiles: a new phone, it starts from the current display settings (#90)")
        }
        active = id
        watched = profiles
        settings.registerOnSharedPreferenceChangeListener(mirror)
    }

    /** The session ended: changes from now on are the car's, not the last phone's. */
    @Synchronized
    fun sessionEnded(context: Context) {
        stopWatching(context)
    }

    @Synchronized
    private fun stopWatching(context: Context? = null) {
        active = null
        watched = null
        context?.getSharedPreferences(Settings.PREFS_NAME, Context.MODE_PRIVATE)
            ?.unregisterOnSharedPreferenceChangeListener(mirror)
    }

    /** Copies a profile into the settings; one at its default in the profile goes back to its default. */
    private fun apply(profiles: SharedPreferences, settings: SharedPreferences, id: String) {
        val edit = settings.edit()
        KEYS.forEach { key -> copy(profiles, edit, "$id/$key", key) }
        // Commit, not apply: the screen is declared to the phone right after, from these values.
        edit.commit()
    }

    private fun store(profiles: SharedPreferences, settings: SharedPreferences, id: String, key: String) {
        val edit = profiles.edit()
        copy(settings, edit, key, "$id/$key")
        edit.apply()
    }

    /** One value from [from] to [to], whatever its type; removed when [from] has none. */
    private fun copy(from: SharedPreferences, to: SharedPreferences.Editor, fromKey: String, toKey: String) {
        when (val value = from.all[fromKey]) {
            null -> to.remove(toKey)
            is Boolean -> to.putBoolean(toKey, value)
            is Int -> to.putInt(toKey, value)
            is Long -> to.putLong(toKey, value)
            is Float -> to.putFloat(toKey, value)
            is String -> to.putString(toKey, value)
            else -> Unit
        }
    }
}
