package com.andrerinas.openheadunit.utils

import android.content.Context
import android.content.SharedPreferences

/**
 * Settings kept for each phone (#90), when [Settings.phoneProfiles] is on: two drivers sharing the
 * car each get their own display settings, and their phone its own connection: wirelessly or not,
 * by itself or once MG4Link is opened, taking the screen or staying in the background. Sound and
 * the car's Wi-Fi and Bluetooth settings stay the car's.
 *
 * Display settings ([KEYS]) are copied into the settings when the phone's session starts, from its
 * service discovery request, before the screen is declared to it; while its session runs, every
 * change of one is copied back into its profile. Connection settings ([CONNECTION_KEYS]) are never
 * copied: each is read for the phone at hand where it is decided (when MG4Link calls a phone, when a
 * phone opens the wireless handshake, when its session starts), and a phone that never had one set
 * follows the car's own value.
 *
 * The phones without settings of their own share the profile [OTHERS]: display settings of their
 * own, made from the settings as they were when the option was turned on, and the car's connection
 * settings. A phone seen for the first time starts from it.
 *
 * A phone is known by its Bluetooth address when MG4Link has it (always for a wireless session; for
 * a USB one, the paired phone its name matches, see [PhoneIdentity]), else by its instance id, else
 * by its name; a profile made under its instance id or name moves to its address once that is known.
 */
object PhoneProfiles {
    private const val PREFS = "phone_profiles"

    /** The profile of the phones without settings of their own. */
    const val OTHERS = "others"

    /** The display settings a profile holds and copies into the settings, by their key in [Settings.PREFS_NAME]. */
    val KEYS: Set<String> = setOf(
        "fullscreen-mode",            // full screen or the car's top bar (two-finger swipe)
        Settings.KEY_DPI_PIXEL_DENSITY, // interface size
        "night-mode",
        "car-pulldown-over-aa",
        "resolutionId",
        "extra-map",
        "map-target",                 // the instrument cluster or MG4 Dash's tile
        "map-theme",
        "cluster-map-dpi",
        "tile-map-dpi",
        "cluster-arrival-battery",
        Settings.KEY_CLUSTER_EDGE_FADE, // edges faded or sharp on the cluster (#108)
        "cluster-media",
        "cluster-advanced-guidance",  // in place of the extra map on the cluster
        "ev-min-charger-arrival-percent", // charging margins sent to Maps (sensor 26): the driver's choice
        "ev-destination-arrival-percent",
    )

    /** The display settings of the profiles made before 2.2.8-beta25, which held no others. */
    private val FIRST_KEYS: Set<String> = setOf(
        "fullscreen-mode", Settings.KEY_DPI_PIXEL_DENSITY, "night-mode", "extra-map", "map-theme", "cluster-map-dpi",
        "tile-map-dpi", "cluster-arrival-battery", "cluster-edge-fade", "cluster-media", "car-pulldown-over-aa",
    )

    private const val AUTO_START = "auto-start-on-boot"
    private const val OPEN = "open-projection-on-connect"

    /** The connection settings a phone's profile can hold, by their key in [Settings.PREFS_NAME]. */
    val CONNECTION_KEYS: Set<String> = setOf(
        Settings.KEY_CONNECTION_MODES, // wireless Android Auto, or USB only
        AUTO_START,                    // the phone connects by itself, or once MG4Link is opened
        OPEN,                          // Android Auto takes the screen, or connects in the background
    )

    /** Which of [KEYS] a profile holds: one absent from it is at its default; the others it has not taken yet. */
    private const val COVERED = "covered"
    private const val LAST = "last"

    @Volatile private var active: String? = null
    private var watched: SharedPreferences? = null

    /** The session's phone as it presented itself, kept to start its profile when the option is turned on. */
    private var current: Array<String?>? = null

    /** The phone that took the wireless handshake, for its session to be known by its Bluetooth address. */
    @Volatile var wirelessPhone: String? = null

    /** Called once the session's phone is known and its settings applied (AapService decides the screen then). */
    @Volatile var onPhoneKnown: (() -> Unit)? = null

    /** Kept here: SharedPreferences only holds its listeners weakly. */
    private val mirror = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        val id = active ?: return@OnSharedPreferenceChangeListener
        if (key != null && key in KEYS && SafePreferences.of(prefs).getBoolean(Settings.KEY_PHONE_PROFILES, false)) {
            store(watched ?: return@OnSharedPreferenceChangeListener, prefs, id, key)
        }
    }

    fun enabled(context: Context): Boolean = car(context).getBoolean(Settings.KEY_PHONE_PROFILES, false)

    private fun car(context: Context): SharedPreferences =
        SafePreferences.of(context.getSharedPreferences(Settings.PREFS_NAME, Context.MODE_PRIVATE))

    private fun profiles(context: Context): SharedPreferences =
        SafePreferences.of(context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE))

    /** A phone's profile id by its Bluetooth address. */
    fun addressId(address: String): String = "bt:" + address.trim().uppercase()

    /**
     * Which profile a phone gets without its address: its per-phone instance id when it sends one,
     * else its own name; a phone that only calls itself "Android" gets none.
     */
    fun profileId(instanceId: String?, phoneName: String?, deviceName: String?): String? = when {
        !instanceId.isNullOrBlank() -> "id:$instanceId"
        !BluetoothHelper.isGenericPhoneName(phoneName) -> "name:${phoneName!!.trim()}"
        !BluetoothHelper.isGenericPhoneName(deviceName) -> "name:${deviceName!!.trim()}"
        else -> null
    }

    /** The profile of the phone whose session runs, when the option is on; null otherwise. */
    val activeId: String? get() = active

    /** The profile the settings screen shows first: the session's phone's, else the last phone's. */
    fun shownFirst(context: Context): String =
        active ?: profiles(context).getString(LAST, null)?.takeIf { known(profiles(context), it) } ?: OTHERS

    /** The phones with settings of their own, by profile id, sorted by name. */
    fun phones(context: Context): List<String> {
        val all = profiles(context).all
        return all.keys.filter { it.endsWith("/known") && all[it] == true }.map { it.removeSuffix("/known") }
            .filter { it != OTHERS }
            .sortedBy { (all["$it/name"] as? String ?: it).lowercase() }
    }

    /** The name a phone gave, or null for [OTHERS] and a phone that never gave one. */
    fun name(context: Context, id: String): String? =
        if (id == OTHERS) null else profiles(context).getString("$id/name", null)

    private fun known(profiles: SharedPreferences, id: String): Boolean = profiles.getBoolean("$id/known", false)

    /**
     * A phone's session starts: its profile goes into the settings, or [OTHERS] into its new profile.
     * [address] is its Bluetooth address when known (see [wirelessPhone], [PhoneIdentity]).
     */
    @Synchronized
    fun sessionStarted(context: Context, address: String?, instanceId: String?, phoneName: String?, deviceName: String?) {
        try {
            stopWatching(context)
            current = arrayOf(address, instanceId, phoneName, deviceName)
            val settings = car(context)
            if (!settings.getBoolean(Settings.KEY_PHONE_PROFILES, false)) return
            val profiles = profiles(context)
            val other = profileId(instanceId, phoneName, deviceName)
            val id = address?.let { addressId(it) } ?: byInstance(profiles, instanceId) ?: other ?: OTHERS
            // A profile made before the address was known moves to it.
            if (other != null && id != other && !known(profiles, id) && known(profiles, other)) {
                move(profiles, other, id)
                AppLog.i("PhoneProfiles: this phone's settings now follow its Bluetooth address (#90)")
            }
            ensureOthers(profiles, settings)
            if (known(profiles, id)) {
                apply(profiles, settings, id)
                AppLog.i("PhoneProfiles: ${if (id == OTHERS) "the other phones' settings" else "this phone's settings"} applied (#90)")
            } else {
                create(profiles, id)
                apply(profiles, settings, id)
                AppLog.i("PhoneProfiles: a new phone, it starts from the other phones' settings (#90)")
            }
            val edit = profiles.edit().putString(LAST, id)
            listOf(phoneName, deviceName).firstOrNull { !BluetoothHelper.isGenericPhoneName(it) }?.trim()
                ?.takeIf { id != OTHERS }?.let { edit.putString("$id/name", it) }
            if (!instanceId.isNullOrBlank() && id != OTHERS) edit.putString("$id/instance", instanceId)
            edit.apply()
            active = id
            watched = profiles
            settings.registerOnSharedPreferenceChangeListener(mirror)
        } finally {
            onPhoneKnown?.invoke()
        }
    }

    /** The session ended: changes from now on are the car's, not the last phone's. */
    @Synchronized
    fun sessionEnded(context: Context) {
        stopWatching(context)
        current = null
        wirelessPhone = null
    }

    /**
     * A configuration backup's settings and profiles are about to be put back (ConfigBackup): the
     * session's phone does not take them into its profile.
     */
    @Synchronized
    fun beforeRestore(context: Context) = stopWatching(context)

    /**
     * They were put back: as when the option is turned on, a running session's phone gets its own
     * settings from them at once, and its changes go to its profile again.
     */
    @Synchronized
    fun restored(context: Context) = optionChanged(context, enabled(context))

    /**
     * The option was turned on or off: [OTHERS] starts from the settings as they are, and a running
     * session's phone gets its profile at once; off, the settings stay as they are.
     */
    @Synchronized
    fun optionChanged(context: Context, on: Boolean) {
        if (!on) {
            stopWatching(context)
            return
        }
        ensureOthers(profiles(context), car(context))
        val phone = current ?: return
        sessionStarted(context, phone[0], phone[1], phone[2], phone[3])
    }

    /**
     * Whether MG4Link may call the phone at [address] or take its wireless handshake: its own
     * settings, or the car's when it has none, must allow wireless Android Auto, and starting by
     * itself unless [userAsked]. Always with the option off: the car's settings decide elsewhere.
     */
    fun allowsWireless(context: Context, address: String?, userAsked: Boolean): Boolean {
        val settings = car(context)
        if (!settings.getBoolean(Settings.KEY_PHONE_PROFILES, false)) return true
        val id = address?.let { addressId(it) } ?: OTHERS
        val profiles = profiles(context)
        return wireless(profiles, settings, id) && (userAsked || autoStart(profiles, settings, id))
    }

    /** Whether a phone, with settings of its own or the car's, uses wireless Android Auto; false with the option off. */
    fun anyWireless(context: Context): Boolean {
        val settings = car(context)
        if (!settings.getBoolean(Settings.KEY_PHONE_PROFILES, false)) return false
        val profiles = profiles(context)
        return (phones(context) + OTHERS).any { wireless(profiles, settings, it) }
    }

    /** Whether a phone, with settings of its own or the car's, connects wirelessly by itself; false with the option off. */
    fun anyStartsWireless(context: Context): Boolean {
        val settings = car(context)
        if (!settings.getBoolean(Settings.KEY_PHONE_PROFILES, false)) return false
        val profiles = profiles(context)
        return (phones(context) + OTHERS).any { wireless(profiles, settings, it) && autoStart(profiles, settings, it) }
    }

    /** Whether Android Auto takes the screen for the session's phone: its own setting, else [carValue]. */
    fun opensScreen(context: Context, carValue: Boolean): Boolean {
        val id = active ?: return carValue
        val profiles = profiles(context)
        return if (id != OTHERS && profiles.contains("$id/$OPEN")) profiles.getBoolean("$id/$OPEN", carValue) else carValue
    }

    /** [listener] hears every change of a phone's own settings, by its key in the profiles ("bt:…/key"). */
    fun listen(context: Context, listener: SharedPreferences.OnSharedPreferenceChangeListener) =
        profiles(context).registerOnSharedPreferenceChangeListener(listener)

    fun stopListening(context: Context, listener: SharedPreferences.OnSharedPreferenceChangeListener) =
        profiles(context).unregisterOnSharedPreferenceChangeListener(listener)

    /** The settings as profile [id] has them, for the settings screen: see [ProfilePrefs]. */
    fun settingsOf(context: Context, id: String): Settings {
        val profiles = profiles(context)
        ensureOthers(profiles, car(context))
        if (id != OTHERS && !known(profiles, id)) create(profiles, id)
        return Settings(context, ProfilePrefs(car(context), profiles, id, live = id == active))
    }

    private fun wireless(profiles: SharedPreferences, settings: SharedPreferences, id: String): Boolean {
        val own = if (id == OTHERS) null else profiles.getStringSet("$id/${Settings.KEY_CONNECTION_MODES}", null)
        val modes = own ?: settings.getStringSet(Settings.KEY_CONNECTION_MODES, null)
        return modes == null || Settings.ConnectionMode.WIFI.key in modes
    }

    private fun autoStart(profiles: SharedPreferences, settings: SharedPreferences, id: String): Boolean =
        if (id != OTHERS && profiles.contains("$id/$AUTO_START")) profiles.getBoolean("$id/$AUTO_START", true)
        else settings.getBoolean(AUTO_START, true)

    private fun byInstance(profiles: SharedPreferences, instanceId: String?): String? {
        if (instanceId.isNullOrBlank()) return null
        return profiles.all.entries.firstOrNull { it.key.endsWith("/instance") && it.value == instanceId }
            ?.key?.removeSuffix("/instance")?.takeIf { known(profiles, it) }
    }

    @Synchronized
    private fun stopWatching(context: Context) {
        active = null
        watched = null
        car(context).unregisterOnSharedPreferenceChangeListener(mirror)
    }

    private fun covered(profiles: SharedPreferences, id: String): Set<String> =
        profiles.getStringSet("$id/$COVERED", null) ?: FIRST_KEYS

    /** [OTHERS], from the settings as they are, the first time it is needed. */
    private fun ensureOthers(profiles: SharedPreferences, settings: SharedPreferences) {
        if (known(profiles, OTHERS)) return
        val edit = profiles.edit().putBoolean("$OTHERS/known", true).putStringSet("$OTHERS/$COVERED", KEYS)
        KEYS.forEach { key -> copy(settings, edit, key, "$OTHERS/$key") }
        edit.commit()
    }

    /** A new phone's profile: [OTHERS]'s display settings, and the car's connection settings until it has its own. */
    private fun create(profiles: SharedPreferences, id: String) {
        val edit = profiles.edit().putBoolean("$id/known", true).putStringSet("$id/$COVERED", covered(profiles, OTHERS))
        KEYS.forEach { key -> copy(profiles, edit, "$OTHERS/$key", "$id/$key") }
        edit.commit()
    }

    /** Every value of profile [from] goes to profile [to]. */
    private fun move(profiles: SharedPreferences, from: String, to: String) {
        val edit = profiles.edit()
        profiles.all.filterKeys { it.startsWith("$from/") }.forEach { (key, _) ->
            copy(profiles, edit, key, to + key.removePrefix(from))
            edit.remove(key)
        }
        if (profiles.getString(LAST, null) == from) edit.putString(LAST, to)
        edit.commit()
    }

    /**
     * Copies a profile into the settings; one at its default in the profile goes back to its default.
     * A display setting the profile does not hold yet keeps its value, which the profile takes.
     */
    private fun apply(profiles: SharedPreferences, settings: SharedPreferences, id: String) {
        val covered = covered(profiles, id)
        val edit = settings.edit()
        val keep = profiles.edit()
        KEYS.forEach { key ->
            if (key in covered) copy(profiles, edit, "$id/$key", key) else copy(settings, keep, key, "$id/$key")
        }
        if (!covered.containsAll(KEYS)) keep.putStringSet("$id/$COVERED", KEYS)
        keep.commit()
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
            is Set<*> -> to.putStringSet(toKey, value.filterIsInstance<String>().toSet())
            else -> Unit
        }
    }

    /**
     * The settings as profile [id] has them, for the settings screen to show and change: its display
     * settings ([KEYS], the live ones when [live], its session running), its connection settings
     * ([CONNECTION_KEYS], the car's until it has its own; always the car's for [OTHERS]), and every
     * other setting the car's.
     */
    private class ProfilePrefs(
        private val settings: SharedPreferences,
        private val profiles: SharedPreferences,
        private val id: String,
        private val live: Boolean,
    ) : SharedPreferences {

        /** Where [key] is kept in the profiles, or null when it is the car's. */
        private fun stored(key: String?): String? = when {
            key == null -> null
            key in KEYS -> if (live) null else "$id/$key"
            key in CONNECTION_KEYS -> if (id == OTHERS) null else "$id/$key"
            else -> null
        }

        /** Where [key] is read from: the profile when it holds it, else the car's settings. */
        private fun source(key: String?): Pair<SharedPreferences, String?> {
            val stored = stored(key) ?: return settings to key
            val own = if (key in KEYS) key in covered(profiles, id) else profiles.contains(stored)
            return if (own) profiles to stored else settings to key
        }

        override fun getAll(): MutableMap<String, *> {
            val all = HashMap<String, Any?>(settings.all)
            (KEYS + CONNECTION_KEYS).forEach { key ->
                val (from, at) = source(key)
                if (from === profiles) {
                    if (profiles.contains(at)) all[key] = profiles.all[at] else all.remove(key)
                }
            }
            return all
        }

        override fun getString(key: String?, defValue: String?): String? = source(key).let { (p, k) -> p.getString(k, defValue) }
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            source(key).let { (p, k) -> p.getStringSet(k, defValues) }
        override fun getInt(key: String?, defValue: Int): Int = source(key).let { (p, k) -> p.getInt(k, defValue) }
        override fun getLong(key: String?, defValue: Long): Long = source(key).let { (p, k) -> p.getLong(k, defValue) }
        override fun getFloat(key: String?, defValue: Float): Float = source(key).let { (p, k) -> p.getFloat(k, defValue) }
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = source(key).let { (p, k) -> p.getBoolean(k, defValue) }
        override fun contains(key: String?): Boolean = source(key).let { (p, k) -> p.contains(k) }

        override fun edit(): SharedPreferences.Editor = Editor()

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) =
            settings.registerOnSharedPreferenceChangeListener(listener)

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) =
            settings.unregisterOnSharedPreferenceChangeListener(listener)

        private inner class Editor : SharedPreferences.Editor {
            private val car = settings.edit()
            private val own = profiles.edit()
            private val taken = mutableSetOf<String>()

            private fun target(key: String?): Pair<SharedPreferences.Editor, String?> {
                val stored = stored(key) ?: return car to key
                if (key in KEYS) taken += key!!
                return own to stored
            }

            override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                target(key).let { (e, k) -> e.putString(k, value) }
                return this
            }

            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor {
                target(key).let { (e, k) -> e.putStringSet(k, values) }
                return this
            }

            override fun putInt(key: String?, value: Int): SharedPreferences.Editor {
                target(key).let { (e, k) -> e.putInt(k, value) }
                return this
            }

            override fun putLong(key: String?, value: Long): SharedPreferences.Editor {
                target(key).let { (e, k) -> e.putLong(k, value) }
                return this
            }

            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor {
                target(key).let { (e, k) -> e.putFloat(k, value) }
                return this
            }

            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor {
                target(key).let { (e, k) -> e.putBoolean(k, value) }
                return this
            }

            override fun remove(key: String?): SharedPreferences.Editor {
                target(key).let { (e, k) -> e.remove(k) }
                return this
            }

            /** Only the car's settings: a profile is never cleared from here. */
            override fun clear(): SharedPreferences.Editor {
                car.clear()
                return this
            }

            private fun takeKeys() {
                if (taken.isEmpty()) return
                val covered = covered(profiles, id)
                if (!covered.containsAll(taken)) {
                    // The settings the profile did not hold yet keep the car's value, as the screen showed them.
                    (KEYS - covered - taken).forEach { key -> copy(settings, own, key, "$id/$key") }
                    own.putStringSet("$id/$COVERED", KEYS)
                }
            }

            override fun commit(): Boolean {
                takeKeys()
                val saved = own.commit()
                return car.commit() && saved
            }

            override fun apply() {
                takeKeys()
                own.apply()
                car.apply()
            }
        }
    }
}
