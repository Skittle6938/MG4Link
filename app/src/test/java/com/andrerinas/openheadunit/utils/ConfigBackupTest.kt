package com.andrerinas.openheadunit.utils

import android.content.Context
import com.andrerinas.openheadunit.vehicle.BatteryCapacityMeter
import com.andrerinas.openheadunit.vehicle.ConsumptionLearning
import com.andrerinas.openheadunit.vehicle.GuidedTrips
import com.andrerinas.openheadunit.vehicle.OwnLearning
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.io.File

/**
 * The configuration's backup on a USB stick: everything MG4Link needs comes back after an
 * uninstall (settings with their types, each phone's own, both learnings, the battery's
 * measurements), what only held for the install does not, and each part can be put back alone.
 */
@ConscryptMode(ConscryptMode.Mode.OFF)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ConfigBackupTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var stick: File

    private fun prefs(name: String) = app.getSharedPreferences(name, Context.MODE_PRIVATE)

    private val stores = listOf(Settings.PREFS_NAME, "phone_profiles", "phone_identity", "battery_capacity_meter")

    /** As after an uninstall: nothing stored, nothing in memory. */
    private fun wipe() {
        stores.forEach { prefs(it).edit().clear().commit() }
        File(app.filesDir, "consumption").deleteRecursively()
        ConsumptionLearning.forget()
        OwnLearning.forget()
        BatteryCapacityMeter.clear(app)
    }

    @Before fun start() {
        PhoneProfiles.sessionEnded(app)
        wipe()
        stick = File(app.cacheDir, "stick").apply { deleteRecursively(); mkdirs() }
        UsbStickExport.simulated = stick
    }

    @After fun end() {
        UsbStickExport.simulated = null
        wipe()
    }

    /** Six trips guided by Maps and three by Waze: both learnings past their first trips. */
    private fun learn() {
        val settings = Settings(app)
        settings.consumptionLearning = true
        settings.otherAppsLearning = true
        repeat(6) {
            val header = ConsumptionLearning.tripHeader(app)!!
            val trip = GuidedTrips.drive(GuidedTrips.town(40) + GuidedTrips.motorway(20))
            trip.header.put(ConsumptionLearning.HEADER, header)
            ConsumptionLearning.onTripEnd(app, trip)
        }
        repeat(3) {
            val header = OwnLearning.tripHeader(app)!!
            OwnLearning.onTripEnd(app, GuidedTrips.ownTrip(header, GuidedTrips.town(30) + GuidedTrips.motorway(30), 1.06, 0.95))
        }
    }

    private fun configure() {
        prefs(Settings.PREFS_NAME).edit()
            .putBoolean("auto-start-on-boot", false)
            .putInt("resolutionId", 3)
            .putLong("odd-long", 1L shl 40)
            .putFloat("battery-net-capacity-v2-kwh", 62.5f)
            .putString("abrp-token", "token")
            .putStringSet("allow-devices", setOf("phone-a", "phone-b"))
            .putBoolean("consumption-learning", true)
            .putBoolean("other-apps-learning", true)
            // Only of this install: never saved.
            .putFloat("last-loc-latitude", 48.8f)
            .putBoolean("has-completed-setup-wizard", true)
            // Found out on the car: with what was learned.
            .putInt("wifi-auto-channel", 149)
            .commit()
        prefs("phone_profiles").edit()
            .putBoolean("bt:AA:BB:CC:DD:EE:FF/known", true)
            .putString("bt:AA:BB:CC:DD:EE:FF/name", "Pixel")
            .putInt("bt:AA:BB:CC:DD:EE:FF/night-mode", 2)
            .putBoolean("others/known", true)
            .commit()
        prefs("phone_identity").edit().putString("id:42", "AA:BB:CC:DD:EE:FF").commit()
        prefs("battery_capacity_meter").edit()
            .putString("samples", """[{"t":1765000000000,"k":61.8,"d":20.0,"o":140.0},{"t":1765500000000,"k":62.4,"d":17.5}]""")
            .putFloat("acc_drop", 6f)
            .commit()
    }

    /** The file as read back from the stick. */
    private fun throughFile(json: JSONObject) = JSONObject(json.toString(1))

    @Test fun everythingComesBack() {
        configure()
        learn()
        val settingsBefore = prefs(Settings.PREFS_NAME).all.filterKeys { it != "last-loc-latitude" && it != "has-completed-setup-wizard" }
        val phonesBefore = prefs("phone_profiles").all
        val identityBefore = prefs("phone_identity").all
        val maps = ConsumptionLearning.both(app)
        val other = OwnLearning.both(app)
        val mix = OwnLearning.mixSnapshot(app)
        val samples = BatteryCapacityMeter.samples(app)
        assertTrue(maps.first.learned >= 4 && other.first.learned == 3)

        val backup = throughFile(ConfigBackup.create(app, 1_766_000_000_000L))
        wipe()
        // Set after the backup: goes back to its default. Only of this install: stays.
        prefs(Settings.PREFS_NAME).edit().putBoolean("cluster-media", true).putFloat("last-loc-latitude", 45f).commit()

        assertTrue(ConfigBackup.restore(app, backup, ConfigBackup.Part.values().toSet()))

        val settingsAfter = prefs(Settings.PREFS_NAME).all
        assertEquals(settingsBefore + ("last-loc-latitude" to 45f), settingsAfter)
        // Each value with the type it was kept as.
        assertTrue(settingsAfter["resolutionId"] is Int)
        assertTrue(settingsAfter["odd-long"] is Long)
        assertTrue(settingsAfter["battery-net-capacity-v2-kwh"] is Float)
        assertEquals(setOf("phone-a", "phone-b"), settingsAfter["allow-devices"])
        assertEquals(phonesBefore, prefs("phone_profiles").all)
        assertEquals(identityBefore, prefs("phone_identity").all)

        val mapsAfter = ConsumptionLearning.both(app)
        assertArrayEquals(maps.first.theta, mapsAfter.first.theta, 1e-12)
        assertEquals(maps.first.learned, mapsAfter.first.learned)
        assertEquals(maps.second.size, mapsAfter.second.size)
        assertEquals(maps.second.map { it.outcome }, mapsAfter.second.map { it.outcome })
        val otherAfter = OwnLearning.both(app)
        assertArrayEquals(other.first.theta, otherAfter.first.theta, 1e-12)
        assertEquals(other.second.size, otherAfter.second.size)
        assertEquals(mix.factors.toList(), OwnLearning.mixSnapshot(app).factors.toList())
        assertEquals(mix.trips.toList(), OwnLearning.mixSnapshot(app).trips.toList())
        assertEquals(samples, BatteryCapacityMeter.samples(app))
        // The drop towards the next measurement starts again.
        assertEquals(0f, BatteryCapacityMeter.progressPercent(app))
    }

    @Test fun eachPartAlone() {
        configure()
        learn()
        val backup = throughFile(ConfigBackup.create(app, 1_766_000_000_000L))
        val learned = ConsumptionLearning.snapshot(app).learned

        // The settings alone: what was learned is left as it is.
        wipe()
        prefs(Settings.PREFS_NAME).edit().putInt("wifi-auto-channel", 36).commit()
        assertTrue(ConfigBackup.restore(app, backup, setOf(ConfigBackup.Part.SETTINGS)))
        assertEquals("token", prefs(Settings.PREFS_NAME).getString("abrp-token", null))
        assertEquals(36, prefs(Settings.PREFS_NAME).getInt("wifi-auto-channel", 0))
        assertEquals("Pixel", prefs("phone_profiles").getString("bt:AA:BB:CC:DD:EE:FF/name", null))
        assertEquals(0, ConsumptionLearning.snapshot(app).learned)
        assertTrue(BatteryCapacityMeter.samples(app).isEmpty())

        // What was learned alone: the settings are left as they are.
        wipe()
        prefs(Settings.PREFS_NAME).edit().putString("abrp-token", "other").commit()
        assertTrue(ConfigBackup.restore(app, backup, setOf(ConfigBackup.Part.LEARNED)))
        assertEquals("other", prefs(Settings.PREFS_NAME).getString("abrp-token", null))
        assertEquals(149, prefs(Settings.PREFS_NAME).getInt("wifi-auto-channel", 0))
        assertTrue(prefs("phone_profiles").all.isEmpty())
        assertEquals(learned, ConsumptionLearning.snapshot(app).learned)
        assertEquals(3, OwnLearning.snapshot(app).learned)
        assertEquals(2, BatteryCapacityMeter.samples(app).size)
    }

    @Test fun aTripUnderWayTeachesNothing() {
        configure()
        learn()
        val backup = throughFile(ConfigBackup.create(app, 1_766_000_000_000L))
        val header = ConsumptionLearning.tripHeader(app)!!
        val stamp = ConsumptionLearning.snapshot(app).stamp
        assertTrue(ConfigBackup.restore(app, backup, setOf(ConfigBackup.Part.LEARNED)))
        assertTrue(ConsumptionLearning.snapshot(app).stamp > stamp)
        val learned = ConsumptionLearning.snapshot(app).learned
        val trip = GuidedTrips.drive(GuidedTrips.town(40) + GuidedTrips.motorway(20))
        trip.header.put(ConsumptionLearning.HEADER, header)
        ConsumptionLearning.onTripEnd(app, trip)
        assertEquals(learned, ConsumptionLearning.snapshot(app).learned)
        assertEquals(ConsumptionLearning.Outcome.CHANGED, ConsumptionLearning.entries(app).last().outcome)
    }

    @Test fun nothingLearnedComesBackAsNothing() {
        configure()
        val backup = throughFile(ConfigBackup.create(app, 1_766_000_000_000L))
        learn()
        assertTrue(ConfigBackup.restore(app, backup, setOf(ConfigBackup.Part.LEARNED)))
        assertEquals(0, ConsumptionLearning.snapshot(app).learned)
        assertTrue(ConsumptionLearning.entries(app).isEmpty())
        assertEquals(0, OwnLearning.snapshot(app).learned)
    }

    @Test fun summary() {
        configure()
        learn()
        val s = ConfigBackup.summary(throughFile(ConfigBackup.create(app, 1_766_000_000_000L)))!!
        assertEquals(1_766_000_000_000L, s.savedAt)
        assertFalse(s.newer)
        // Neither what is never saved nor what was found out on the car.
        assertEquals(prefs(Settings.PREFS_NAME).all.size - 3, s.settings)
        assertEquals(1, s.phones)
        assertEquals(ConsumptionLearning.snapshot(app).learned, s.mapsTrips)
        assertEquals(3, s.otherTrips)
        assertEquals(2, s.capacitySamples)
    }

    @Test fun notABackupChangesNothing() {
        configure()
        val before = prefs(Settings.PREFS_NAME).all
        val other = JSONObject().put("app", "Other").put("settings", JSONObject())
        assertNull(ConfigBackup.summary(other))
        assertFalse(ConfigBackup.restore(app, other, ConfigBackup.Part.values().toSet()))
        assertEquals(before, prefs(Settings.PREFS_NAME).all)
        // A later MG4Link's file: listed, but not put back.
        val newer = throughFile(ConfigBackup.create(app, 1_766_000_000_000L)).put("format", ConfigBackup.FORMAT + 1)
        assertTrue(ConfigBackup.summary(newer)!!.newer)
        prefs(Settings.PREFS_NAME).edit().clear().commit()
        assertFalse(ConfigBackup.restore(app, newer, ConfigBackup.Part.values().toSet()))
        assertTrue(prefs(Settings.PREFS_NAME).all.isEmpty())
    }

    @Test fun onTheStick() {
        configure()
        val first = ConfigBackup.save(app, 1_766_000_000_000L)!!
        val second = ConfigBackup.save(app, 1_766_100_000_000L)!!
        assertEquals(stick, first.parentFile)
        assertTrue(first.name, Regex("""mg4link_backup_\d{4}-\d{2}-\d{2}_\d{4}\.json""").matches(first.name))
        // Not backups: left out.
        File(stick, "mg4link_backup_damaged.json").writeText("{")
        File(stick, "mg4link_backup_other.json").writeText("""{"app":"Other","settings":{}}""")
        File(stick, "notes.json").writeText(first.readText())
        val found = ConfigBackup.found(app)
        assertEquals(listOf(second.name, first.name), found.map { it.file.name })
        assertEquals(1_766_100_000_000L, found[0].summary.savedAt)
    }

    @Test fun typesAndOddValues() {
        val values = mapOf(
            "b" to true, "i" to -7, "l" to Long.MAX_VALUE, "f" to 0.1f, "s" to "é \"quoted\"", "set" to setOf("", "x"),
            "nan" to Float.NaN,
        )
        val back = ConfigBackup.fromJson(JSONObject(ConfigBackup.toJson(values).toString()))
        assertEquals(values - "nan", back)
        // A value of the wrong type for its object is left out, the rest is read.
        val odd = JSONObject("""{"int":{"a":"3","b":4,"c":4.5},"boolean":{"d":1,"e":false},"set":{"g":"x"}}""")
        assertEquals(mapOf("b" to 4, "e" to false), ConfigBackup.fromJson(odd))
    }
}
