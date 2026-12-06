package com.andrerinas.openheadunit.vehicle

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/**
 * MG4 Dash's settings file read as MG4Link reads it on the car (#94): its battery measurement, a
 * reset made with MG4 Dash's button, and the moments MG4 Dash is rewriting the file.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [33])
class Mg4DashBatteryFileTest {

    private val context: Context = RuntimeEnvironment.getApplication()
    private val now = System.currentTimeMillis()
    private val day = 24 * 3600_000L
    private lateinit var file: File

    @Before
    fun setUp() {
        val dataDir = Files.createTempDirectory("mg4dash").toFile()
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = Mg4DashBattery.PACKAGE
            applicationInfo = ApplicationInfo().apply {
                packageName = Mg4DashBattery.PACKAGE
                this.dataDir = dataDir.path
            }
        })
        val prefsDir = File(context.packageManager.getApplicationInfo(Mg4DashBattery.PACKAGE, 0).dataDir, "shared_prefs")
        prefsDir.mkdirs()
        file = File(prefsDir, "mg4launcher.xml")
        Mg4DashBattery.forgetLastReading()
        BatteryCapacityMeter.clear(context)
    }

    /** MG4 Dash's last reading lives as long as the test JVM: another class must not get it without MG4 Dash. */
    @After
    fun tearDown() {
        Mg4DashBattery.forgetLastReading()
        BatteryCapacityMeter.clear(context)
    }

    /** MG4 Dash's file, as Android writes SharedPreferences, with samples dated [times]. */
    private fun dashText(model: Int?, times: List<Long>?, kwh: Double = 60.0) = buildString {
        append("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n")
        if (model != null) append("    <int name=\"battery_model\" value=\"$model\" />\n")
        append("    <long name=\"soh_updated\" value=\"$now\" />\n")
        if (times != null) {
            val json = times.joinToString(",", "[", "]") { """{"t":$it,"k":$kwh,"d":20,"m":120.0}""" }
            append("    <string name=\"cap_samples\">${json.replace("\"", "&quot;")}</string>\n")
        }
        append("    <boolean name=\"vertical_dock\" value=\"true\" />\n</map>\n")
    }

    private fun writeDash(text: String, stamp: Long) {
        file.writeText(text)
        file.setLastModified(stamp)
    }

    /** MG4Link's own measurement: one sample, enough to see whether it is kept or cleared. */
    private fun ownMeasurement() {
        context.getSharedPreferences("battery_capacity_meter", Context.MODE_PRIVATE).edit()
            .putString("samples", """[{"t":${now - day},"k":55.0,"d":20.0}]""").commit()
    }

    private fun ownSamples() = BatteryCapacityMeter.samples(context).size

    @Test
    fun `a reset in MG4 Dash clears MG4Link's own measurement too`() {
        ownMeasurement()
        writeDash(dashText(64, listOf(now - 2 * day, now - day)), 1_000_000L)
        assertEquals(60f, Mg4DashBattery.read(context)!!.measuredKwh!!, 0.01f)
        assertEquals(1, ownSamples())

        // MG4 Dash's button deletes its samples and keeps the battery chosen.
        writeDash(dashText(64, null), 2_000_000L)
        val afterReset = Mg4DashBattery.read(context)!!
        assertEquals(64, afterReset.pack)
        assertNull(afterReset.measuredKwh)
        assertEquals(0, ownSamples())
    }

    @Test
    fun `a reset read only after MG4 Dash's next measurement is still seen`() {
        ownMeasurement()
        writeDash(dashText(64, listOf(now - 2 * day, now - day)), 1_000_000L)
        Mg4DashBattery.read(context)
        writeDash(dashText(64, listOf(now)), 2_000_000L)
        Mg4DashBattery.read(context)
        assertEquals(0, ownSamples())
    }

    @Test
    fun `MG4 Dash's next measurement is not a reset`() {
        ownMeasurement()
        writeDash(dashText(64, listOf(now - 2 * day, now - day)), 1_000_000L)
        Mg4DashBattery.read(context)
        writeDash(dashText(64, listOf(now - 2 * day, now - day, now)), 2_000_000L)
        Mg4DashBattery.read(context)
        assertEquals(1, ownSamples())
    }

    @Test
    fun `while MG4 Dash rewrites its file the last reading holds and nothing is cleared`() {
        ownMeasurement()
        writeDash(dashText(64, listOf(now - 2 * day, now - day)), 1_000_000L)
        val before = Mg4DashBattery.read(context)
        assertNotNull(before!!.measuredKwh)

        // Android renames the file to .bak, then writes a new one: empty at first.
        File(file.path + ".bak").writeText(dashText(64, listOf(now - 2 * day, now - day)))
        writeDash("", 2_000_000L)
        assertEquals(before, Mg4DashBattery.read(context))
        assertEquals(1, ownSamples())

        // Cut short, before the samples (also what a power cut can leave).
        File(file.path + ".bak").delete()
        val whole = dashText(64, listOf(now - 2 * day, now - day, now), kwh = 58.0)
        writeDash(whole.substring(0, whole.indexOf("    <string name=\"cap_samples\"")), 3_000_000L)
        assertEquals(before, Mg4DashBattery.read(context))
        assertEquals(1, ownSamples())

        // Finished with the same date: read again, not kept from the cut copy.
        writeDash(whole, 3_000_000L)
        assertEquals(58f, Mg4DashBattery.read(context)!!.measuredKwh!!, 0.01f)
        assertEquals(1, ownSamples())
    }

    @Test
    fun `an older copy of MG4 Dash's file is not a reset`() {
        ownMeasurement()
        writeDash(dashText(64, listOf(now - 2 * day, now - day)), 1_000_000L)
        Mg4DashBattery.read(context)
        // A backup restored in MG4 Dash, holding only older samples, then a new sample.
        writeDash(dashText(64, listOf(now - 3 * day, now - 2 * day)), 2_000_000L)
        Mg4DashBattery.read(context)
        writeDash(dashText(64, listOf(now - 3 * day, now - 2 * day, now)), 3_000_000L)
        Mg4DashBattery.read(context)
        assertEquals(1, ownSamples())
    }

    @Test
    fun `after a reset with no battery chosen MG4 Dash gives nothing, not its old value`() {
        writeDash(dashText(null, listOf(now - 2 * day, now - day)), 1_000_000L)
        assertEquals(64, Mg4DashBattery.read(context)!!.pack)
        writeDash(dashText(null, null), 2_000_000L)
        assertNull(Mg4DashBattery.read(context))
    }

    @Test
    fun `an unreadable file is no answer and clears nothing`() {
        ownMeasurement()
        writeDash(dashText(64, listOf(now - day)), 1_000_000L)
        val before = Mg4DashBattery.read(context)
        writeDash("<?xml version='1.0' encoding='utf-8' ?>\n<map>\n    <string name=\"cap_samples\">[{&quot;t", 2_000_000L)
        assertEquals(before, Mg4DashBattery.read(context))
        writeDash(dashText(64, null).replace("<map>", "<map><map>"), 3_000_000L)
        assertEquals(before, Mg4DashBattery.read(context))
        assertEquals(1, ownSamples())
    }

    @Test
    fun `without MG4 Dash nothing is read and MG4Link keeps its own measurement`() {
        ownMeasurement()
        shadowOf(context.packageManager).removePackage(Mg4DashBattery.PACKAGE)
        assertNull(Mg4DashBattery.read(context))
        assertEquals(1, ownSamples())
    }
}
