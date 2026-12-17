package com.andrerinas.openheadunit.utils

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier

/**
 * A driver updating MG4Link keeps the settings file of the version they had. Every setting a
 * released version kept (settings-history.tsv, written by scripts/settings_history.py from the
 * release tags), and every one this version reads, is stored with values of the type it was kept
 * as, odd ones included, and every setting must still read without an error.
 */
@ConscryptMode(ConscryptMode.Mode.OFF)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class SettingsUpgradeTest {

    private val context: Context = RuntimeEnvironment.getApplication()

    private fun prefs() = context.getSharedPreferences(Settings.PREFS_NAME, Context.MODE_PRIVATE)

    /** Values stored, pass after pass: usual ones, then edges and leftovers no version wrote on purpose. */
    private val values: Map<String, List<Any>> = mapOf(
        "Boolean" to listOf(true, false),
        "Int" to listOf(1, 0, -1, 99, 100_000, Int.MAX_VALUE, Int.MIN_VALUE),
        "Long" to listOf(1L, 0L, -1L, Long.MAX_VALUE),
        "Float" to listOf(1.5f, 0f, -1f, 100f, 1e9f),
        "String" to listOf("1", "", "x", "-1", "true", "[]", "{}", " "),
        "StringSet" to listOf(setOf("x"), emptySet<String>(), setOf("", "00:11:22:33:44:55")),
    )

    /** Each key with the types it was kept as, over all releases and in this version's source. */
    private val history: Map<String, List<String>> by lazy {
        val pairs = mutableSetOf<Pair<String, String>>()
        javaClass.getResourceAsStream("/settings-history.tsv")!!.bufferedReader().useLines { lines ->
            lines.filter { it.isNotBlank() && !it.startsWith("#") }.forEach { line ->
                val columns = line.split('\t')
                pairs += columns[0] to columns[1]
            }
        }
        pairs += sourceKeys()
        pairs.groupBy({ it.first }, { it.second }).mapValues { (_, types) -> types.distinct().sorted() }
    }

    /** The keys and types Settings.kt reads and writes today, as the script finds them in each release. */
    private fun sourceKeys(): Set<Pair<String, String>> {
        val source = File("src/main/java/com/andrerinas/openheadunit/utils/Settings.kt").readText()
        val constants = Regex("""\bval\s+([A-Z][A-Z0-9_]*)\s*=\s*"([^"\\]+)"""").findAll(source)
            .associate { it.groupValues[1] to it.groupValues[2] }
        return Regex("""\.(?:get|put)(StringSet|Boolean|String|Float|Long|Int)\(\s*(?:([A-Z][A-Z0-9_]*)|"([^"\\]+)")\s*[,)]""")
            .findAll(source).mapNotNull { match ->
                val (type, constant, literal) = match.destructured
                (literal.ifEmpty { constants[constant] })?.let { it to type }
            }.toSet()
    }

    private val getters = Settings::class.java.declaredMethods.filter {
        Modifier.isPublic(it.modifiers) && !Modifier.isStatic(it.modifiers) && it.parameterCount == 0 &&
            (it.name.startsWith("get") || it.name.startsWith("is")) && it.returnType != Void.TYPE
    }.sortedBy { it.name }

    private fun fill(pass: Int) {
        val edit = prefs().edit().clear()
        for ((key, types) in history) {
            val choices = values.getValue(types[pass % types.size])
            put(edit, key, choices[pass % choices.size])
        }
        edit.commit()
    }

    private fun put(edit: SharedPreferences.Editor, key: String, value: Any) {
        when (value) {
            is Boolean -> edit.putBoolean(key, value)
            is Int -> edit.putInt(key, value)
            is Long -> edit.putLong(key, value)
            is Float -> edit.putFloat(key, value)
            is String -> edit.putString(key, value)
            is Set<*> -> edit.putStringSet(key, value.map { it as String }.toSet())
        }
    }

    /** What MG4Link does with the settings at its start, then every setting read: the errors. */
    private fun readAll(): List<String> {
        val errors = mutableListOf<String>()
        fun attempt(name: String, read: () -> Unit) {
            try {
                read()
            } catch (e: InvocationTargetException) {
                errors += "$name: ${e.targetException}"
            } catch (e: Throwable) {
                errors += "$name: $e"
            }
        }
        attempt("retireVideoTestOptions") { Settings(context).retireVideoTestOptions() }
        attempt("HardwareDecodingMigration") { HardwareDecodingMigration.apply(SafePreferences.of(prefs())) }
        val settings = Settings(context)
        for (getter in getters) attempt(getter.name) { getter.invoke(settings) }
        attempt("startsWithCar") { Settings.startsWithCar(context) }
        attempt("autoStartBluetoothDeviceMacs") { Settings.syncAutoStartBtMacsToDeviceStorage(context, settings.autoStartBluetoothDeviceMacs) }
        attempt("LocaleHelper") { LocaleHelper.preference(context) }
        return errors
    }

    @Test
    fun `the history holds every release's settings`() {
        assertTrue("${history.size} keys", history.size > 200)
        // The state of health was kept as a whole number before 2.0.0-beta15.
        assertEquals(listOf("Float", "Int"), history["battery-state-of-health-percent"])
        assertTrue(getters.size > 100)
    }

    /** Found by the test below: an entry that did not read threw at every steering wheel key press. */
    @Test
    fun `remapped keys read back, and an entry that does not read is skipped`() {
        val settings = Settings(context)
        settings.keyCodes = mutableMapOf(24 to 25, -1 to 5, 3 to -1)
        assertEquals(mapOf(24 to 25, -1 to 5, 3 to -1), Settings(context).keyCodes)
        prefs().edit().putStringSet("key-codes", setOf("24-25", "x", "7", "", "1-2-3", "99999999999-1")).commit()
        assertEquals(mapOf(24 to 25), Settings(context).keyCodes)
    }

    /**
     * A backup made by a later version, or a file edited by hand, can give any setting any type
     * (ConfigBackup): every setting still reads, as its default or as the number converted.
     */
    @Test
    fun `a setting kept with any type reads without an error`() {
        val errors = mutableListOf<String>()
        for ((type, choices) in values) {
            for ((i, value) in choices.withIndex()) {
                val edit = prefs().edit().clear()
                for (key in history.keys) put(edit, key, value)
                edit.commit()
                errors += readAll().map { "every setting a $type ($i): $it" }
            }
        }
        assertTrue(errors.take(40).joinToString("\n"), errors.isEmpty())
        // A number kept as another kind of number keeps its value.
        prefs().edit().clear().putFloat("resolutionId", 3f).putInt("battery-net-capacity-v2-kwh", 62)
            .putInt("battery-state-of-health-percent", 93).commit()
        val settings = Settings(context)
        assertEquals(3, settings.resolutionId)
        assertEquals(62f, settings.batteryNetCapacityKwh)
        assertEquals(93f, settings.batteryStateOfHealthPercent)
    }

    @Test
    fun `every setting kept by an earlier version reads without an error`() {
        prefs().edit().clear().commit()
        val errors = readAll().map { "fresh install: $it" }.toMutableList()
        val passes = values.values.maxOf { it.size }
        for (pass in 0 until passes) {
            fill(pass)
            errors += readAll().map { "pass $pass: $it" }
        }
        assertTrue(errors.joinToString("\n"), errors.isEmpty())
    }
}
