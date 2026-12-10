package com.andrerinas.openheadunit.vehicle

import android.content.Context
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.aap.Mg4DashContract
import com.andrerinas.openheadunit.utils.AppLog

/**
 * The battery MG4Link and MG4 Dash agree on (shared plan of 10 Dec 2026), in the global setting
 * [Mg4DashContract.GLOBAL_BATTERY]: `<51|64|77>;<auto|manual>;<dash|link>`, with `;old` for a choice
 * taken over from an older version. Each app works without the other.
 *
 * - A choice made by hand in either app is always written, and the other app takes it as its own.
 * - The voltage detection ([BatteryVoltage]) decides once per car: its value is written only when
 *   the key is absent, and never changes by itself afterwards.
 * - MG4 Dash detects when it is installed. MG4Link detects when MG4 Dash is not installed, or when
 *   the key is still absent after [STARTS_BEFORE_DETECTING] MG4Link starts with readings.
 * - Back to automatic in MG4Link's settings takes a choice by hand away (the key is deleted); a
 *   detected value stays. No app writes the key again from its own copy.
 */
object SharedBattery {
    private const val TAG = "MG4Link"
    private const val PREFS = "shared_battery"
    private const val KEY_DONE = "detection_done"
    private const val KEY_STARTS = "starts_with_readings"
    private const val KEY_MIGRATED = "old_choice_migrated"
    private const val KEY_COPY = "copy"
    private const val KEY_NMC = "nmc_seen"

    const val STARTS_BEFORE_DETECTING = 3
    val PACKS = setOf(51, 64, 77)

    data class Value(val pack: Int, val manual: Boolean, val writer: String, val old: Boolean = false) {
        /** Strict writing: lower case, no spaces. */
        fun format(): String = "$pack;${if (manual) "manual" else "auto"};$writer" + if (old) ";old" else ""
    }

    /** The key as read: present, absent (never written, deleted or empty) or unreadable. */
    sealed class Key {
        data class Present(val value: Value) : Key()
        object Absent : Key()
        object Unreadable : Key()
    }

    /**
     * Tolerant reading: spaces around fields and case are ignored, and so are fields after the
     * third except `old`, so that a later version does not make the key unreadable to this one.
     */
    fun parse(raw: String?): Key {
        if (raw == null || raw.isBlank()) return Key.Absent
        val parts = raw.split(';').map { it.trim().lowercase() }
        if (parts.size < 3) return Key.Unreadable
        val pack = parts[0].toIntOrNull()?.takeIf { it in PACKS } ?: return Key.Unreadable
        val manual = when (parts[1]) { "manual" -> true; "auto" -> false; else -> return Key.Unreadable }
        val writer = parts[2].takeIf { it == "dash" || it == "link" } ?: return Key.Unreadable
        return Key.Present(Value(pack, manual, writer, old = parts.drop(3).contains("old")))
    }

    private fun Key.value(): Value? = (this as? Key.Present)?.value

    /** What a detected [pack] writes: its value only when the key is absent, else nothing. */
    fun onDetected(current: Key, pack: Int): Value? =
        if (current == Key.Absent) Value(pack, manual = false, writer = "link") else null

    /** What a choice by hand writes: always. */
    fun onManual(pack: Int): Value = Value(pack, manual = true, writer = "link")

    /** MG4Link's own choice from an older version: written once, only over an absent or detected key. */
    fun onOldChoice(current: Key, pack: Int): Value? = when {
        current == Key.Absent || current.value()?.manual == false -> Value(pack, manual = true, writer = "link", old = true)
        else -> null
    }

    /** Whether going back to automatic deletes the key: only when it holds a choice by hand. */
    fun autoDeletes(current: Key): Boolean = current.value()?.manual == true

    /**
     * Whether MG4Link detects now: the key absent, no copy of it and no choice by hand here, and
     * MG4 Dash not installed or silent for [STARTS_BEFORE_DETECTING] starts.
     */
    fun shouldDetect(done: Boolean, current: Key, hasCopy: Boolean, ownChoice: Boolean, dashInstalled: Boolean, starts: Int): Boolean =
        !done && current == Key.Absent && !hasCopy && !ownChoice && (!dashInstalled || starts >= STARTS_BEFORE_DETECTING)

    /** What changes here after reading the key, given this app's [copy] of the last key read. */
    enum class Action { NONE, TAKE_MANUAL, DROP_OWN_CHOICE, RESET }

    fun onKeyRead(current: Key, copy: Value?): Action = when (current) {
        is Key.Present -> if (current.value.manual) Action.TAKE_MANUAL else Action.DROP_OWN_CHOICE
        Key.Absent -> if (copy != null) Action.RESET else Action.NONE
        Key.Unreadable -> Action.NONE
    }

    /** The pack the key gives this app: the key, or the copy while the key is unreadable. */
    fun packFrom(current: Key, copy: Value?): Int? = when (current) {
        is Key.Present -> current.value.pack
        Key.Unreadable -> copy?.pack
        Key.Absent -> null
    }

    /**
     * The battery MG4Link uses while nothing better is known: [fallback], but 64 instead of 51 once
     * the voltage said NMC.
     */
    fun interimPack(fallback: Int, nmcSeen: Boolean): Int = if (nmcSeen && fallback == 51) 64 else fallback

    /** Nameplate kWh of a version, for the key. */
    fun packOf(variant: Mg4Variant): Int = when (variant) {
        Mg4Variant.STANDARD -> 51
        Mg4Variant.LONG_RANGE, Mg4Variant.COMFORT -> 64
        Mg4Variant.EXTENDED_RANGE -> 77
    }

    /** The version for a pack from the key: a Comfort chosen here stays Comfort for a 64. */
    fun variantOf(pack: Int, own: String): Mg4Variant = when (pack) {
        51 -> Mg4Variant.STANDARD
        77 -> Mg4Variant.EXTENDED_RANGE
        else -> if (own == Mg4Variant.COMFORT.key) Mg4Variant.COMFORT else Mg4Variant.LONG_RANGE
    }

    // --- On the car ---------------------------------------------------------------------------

    private val detector = BatteryVoltage.Detector()
    @Volatile private var countedThisStart = false

    private fun raw(context: Context): String? =
        android.provider.Settings.Global.getString(context.contentResolver, Mg4DashContract.GLOBAL_BATTERY)

    fun read(context: Context): Key = runCatching { parse(raw(context)) }.getOrDefault(Key.Unreadable)

    private fun put(context: Context, value: String?): Boolean = runCatching {
        android.provider.Settings.Global.putString(context.contentResolver, Mg4DashContract.GLOBAL_BATTERY, value)
    }.onFailure { AppLog.w("$TAG shared battery not written: ${it.message}") }.getOrDefault(false)

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun copy(context: Context): Value? = parse(prefs(context).getString(KEY_COPY, null)).value()

    /** The copy follows the key as read again, never what this app meant to write. */
    private fun refreshCopy(context: Context): Key {
        val key = read(context)
        key.value()?.let { prefs(context).edit().putString(KEY_COPY, it.format()).apply() }
        return key
    }

    private fun write(context: Context, value: Value) {
        if (put(context, value.format())) AppLog.i("$TAG shared battery written: ${value.format()}")
        refreshCopy(context)
    }

    private fun ownChoice(context: Context): Boolean =
        App.provide(context).settings.mg4Variant != Mg4Variant.AUTO

    /** Pack from the key (or its copy while it is unreadable), for the capacity used everywhere. */
    fun pack(context: Context): Int? = packFrom(read(context), copy(context))

    /** Whether the voltage already said NMC on this car (kept across starts). */
    fun nmcSeen(context: Context): Boolean = detector.nmcSeen || prefs(context).getBoolean(KEY_NMC, false)

    private fun dashInstalled(context: Context): Boolean = runCatching {
        context.packageManager.getApplicationInfo(Mg4DashContract.MG4DASH_PACKAGE, 0).enabled
    }.getOrDefault(false)

    /**
     * At start and every minute: an older choice by hand goes to the key (once), then this app
     * follows the key as the shared plan's table says.
     */
    fun sync(context: Context) {
        val settings = App.provide(context).settings
        val p = prefs(context)
        if (!p.getBoolean(KEY_MIGRATED, false)) {
            val own = Mg4Variant.entries.firstOrNull { it.key == settings.mg4Variant }
                ?: Mg4Variant.LONG_RANGE.takeIf { settings.mg4Variant == "xpower" }
            if (own != null) onOldChoice(read(context), packOf(own))?.let { write(context, it) }
            p.edit().putBoolean(KEY_MIGRATED, true).apply()
        }
        val key = read(context)
        when (onKeyRead(key, copy(context))) {
            Action.TAKE_MANUAL -> {
                val value = key.value()!!
                refreshCopy(context)
                val variant = variantOf(value.pack, settings.mg4Variant)
                if (settings.mg4Variant != variant.key) {
                    settings.mg4Variant = variant.key
                    settings.batteryNetCapacityKwh = variant.usableKwh
                    settings.batteryCapacityManual = true
                    AppLog.i("$TAG battery chosen by hand (${value.writer}) taken over: ${variant.label}")
                }
            }
            Action.DROP_OWN_CHOICE -> {
                refreshCopy(context)
                if (ownChoice(context)) {
                    settings.mg4Variant = Mg4Variant.AUTO
                    settings.batteryCapacityManual = false
                    AppLog.i("$TAG battery detected (${key.value()!!.format()}): own choice by hand dropped")
                }
            }
            Action.RESET -> {
                // Someone went back to automatic: the copy and the own choice go, NMC seen stays.
                p.edit().remove(KEY_COPY).putBoolean(KEY_DONE, false).apply()
                if (ownChoice(context)) {
                    settings.mg4Variant = Mg4Variant.AUTO
                    settings.batteryCapacityManual = false
                }
                AppLog.i("$TAG shared battery deleted: back to automatic, detection resumes")
            }
            Action.NONE -> Unit
        }
    }

    /** A choice by hand in MG4Link's settings: [variant], or null for automatic. */
    fun onChoice(context: Context, variant: Mg4Variant?) {
        if (variant != null) {
            write(context, onManual(packOf(variant)))
            return
        }
        if (autoDeletes(read(context))) {
            put(context, null)
            AppLog.i("$TAG shared battery deleted: back to automatic")
        }
        if (read(context) == Key.Absent) prefs(context).edit().remove(KEY_COPY).putBoolean(KEY_DONE, false).apply()
    }

    /** One reading from the car (every second): the voltage detection, when MG4Link is the one to do it. */
    fun onReading(context: Context, r: com.evsuite.hardware.EVHardware.CapacityReading, now: Long) {
        val percent = r.precisePercent ?: r.percent?.toFloat()
        val verdict = BatteryVoltage.classify(percent, r.volts, r.amps, r.plugged)
        if (verdict == BatteryVoltage.Verdict.NONE) return
        val p = prefs(context)
        if (!countedThisStart) {
            countedThisStart = true
            // Counted up to the threshold only: no write at every start after that.
            val starts = p.getInt(KEY_STARTS, 0)
            if (starts < STARTS_BEFORE_DETECTING) p.edit().putInt(KEY_STARTS, starts + 1).apply()
        }
        val done = p.getBoolean(KEY_DONE, false)
        if (done) return
        val current = read(context)
        val hasCopy = p.getString(KEY_COPY, null) != null
        if (!shouldDetect(done, current, hasCopy, ownChoice(context),
                current == Key.Absent && dashInstalled(context), p.getInt(KEY_STARTS, 0))) return
        val seenBefore = detector.nmcSeen
        val pack = detector.reading(verdict, now)
        if (detector.nmcSeen && !seenBefore && !p.getBoolean(KEY_NMC, false)) {
            p.edit().putBoolean(KEY_NMC, true).apply()
            AppLog.i("$TAG battery voltage says NMC (64 or 77 kWh)")
        }
        if (pack == null) return
        AppLog.i("$TAG battery by voltage: $pack kWh (${"%.1f".format(r.volts)} V at ${"%.1f".format(percent)} %)")
        if (pack == 51) p.edit().remove(KEY_NMC).apply()
        onDetected(read(context), pack)?.let { write(context, it) }
        p.edit().putBoolean(KEY_DONE, true).apply()
    }

    /** For the compatibility report. */
    fun describe(context: Context): String {
        val p = prefs(context)
        val raw = runCatching { raw(context) }.getOrNull()
        return "key=${raw ?: "-"} copy=${p.getString(KEY_COPY, null) ?: "-"} detected=${p.getBoolean(KEY_DONE, false)} " +
            "nmc=${nmcSeen(context)} starts=${p.getInt(KEY_STARTS, 0)}"
    }
}
