package com.andrerinas.openheadunit.utils

import android.app.Application
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/**
 * Defaults a fresh install gets, and the migration of older settings: a changed default reaches
 * every driver at the next update, so each one here was chosen on purpose.
 */
// Settings tests do not use TLS; the app bundles an Android-only Conscrypt native library.
@ConscryptMode(ConscryptMode.Mode.OFF)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class SettingsDefaultsTest {

    private lateinit var context: Context
    private lateinit var settings: Settings

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences(Settings.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        settings = Settings(context)
    }

    private fun prefs() = context.getSharedPreferences(Settings.PREFS_NAME, Context.MODE_PRIVATE)

    @Test
    fun `the first call to the phone waits 15 s by default and stays within 0 to 60 s`() {
        assertEquals(true, settings.waitForBluetoothLinks)
        assertEquals(false, settings.dongleBluetoothGuard)
        assertEquals(false, settings.phoneHotspotMode)
        assertEquals(15, settings.firstPhoneCallDelaySeconds)
        settings.firstPhoneCallDelaySeconds = 0
        assertEquals(0, settings.firstPhoneCallDelaySeconds)
        settings.firstPhoneCallDelaySeconds = 500
        assertEquals(60, settings.firstPhoneCallDelaySeconds)
    }

    @Test
    fun `Android Auto takes the screen when the phone connects by default`() {
        assertTrue(settings.openProjectionOnConnect)
    }

    @Test
    fun `Start with the car in the background keeps Android Auto off the screen`() {
        settings.openProjectionOnConnect = false
        assertFalse(settings.openProjectionOnConnect)
        assertTrue(settings.autoStartOnBoot)
    }

    @Test
    fun `phone hotspot mode starts the service with the car even when autoStartOnBoot is off`() {
        settings.autoStartOnBoot = false
        assertFalse(Settings.startsWithCar(context))
        settings.phoneHotspotMode = true
        assertTrue(Settings.startsWithCar(context))
        settings.phoneHotspotMode = false
        assertFalse(Settings.startsWithCar(context))
    }

    @Test
    fun `rememberPhoneHotspotSsid normalizes, ignores placeholders and deduplicates`() {
        assertTrue(settings.knownPhoneHotspotSsids.isEmpty())
        settings.rememberPhoneHotspotSsid(null)
        settings.rememberPhoneHotspotSsid("")
        settings.rememberPhoneHotspotSsid("<unknown ssid>")
        assertTrue(settings.knownPhoneHotspotSsids.isEmpty())
        settings.rememberPhoneHotspotSsid("\"MyPhone\"")
        settings.rememberPhoneHotspotSsid("  MyPhone  ")
        settings.rememberPhoneHotspotSsid("SecondPhone")
        assertEquals(setOf("MyPhone", "SecondPhone"), Settings(context).knownPhoneHotspotSsids)
    }

    @Test
    fun `defaultPhoneHotspotMode turns on only for firmwares blocking car-hotspot wireless AA`() {
        assertTrue(Settings.defaultPhoneHotspotMode("SWI165-29958-1300R11"))
        assertTrue(Settings.defaultPhoneHotspotMode("SWI68-29958-1300R46"))
        assertTrue(Settings.defaultPhoneHotspotMode("SWI69-29958-1100R21"))
        assertTrue(Settings.defaultPhoneHotspotMode("SWI131-29958-1100R05"))
        assertTrue(Settings.defaultPhoneHotspotMode("SWI132-29958-1100R29"))
        assertFalse(Settings.defaultPhoneHotspotMode("SWI69-29958-1100R45"))
        assertFalse(Settings.defaultPhoneHotspotMode("SWI68-29958-1300R63"))
        assertFalse(Settings.defaultPhoneHotspotMode("unknown"))
    }

    @Test
    fun `trip recording off by default`() {
        assertFalse(settings.tripRecording)
    }

    @Test
    fun `both consumption learnings on by default, each margin 2 percent and kept within 0 to 5`() {
        assertTrue(settings.consumptionLearning)
        assertTrue(settings.otherAppsLearning)
        assertEquals(2, settings.otherAppsMarginPercent)
        settings.otherAppsMarginPercent = 7
        assertEquals(5, settings.otherAppsMarginPercent)
        assertEquals(2, settings.consumptionMarginPercent)
        settings.consumptionMarginPercent = 9
        assertEquals(5, settings.consumptionMarginPercent)
        settings.consumptionMarginPercent = -1
        assertEquals(0, settings.consumptionMarginPercent)
        prefs().edit().putInt("consumption-margin-percent", 40).commit()
        assertEquals(5, Settings(context).consumptionMarginPercent)
    }

    @Test
    fun `a value set is read back`() {
        settings.audioLatencyMultiplier = 1
        assertEquals(1, Settings(context).audioLatencyMultiplier)
    }

    /** #86: 100 dpi on the cluster, small enough to leave Maps room for its arrival bar; 160 in a tile. */
    @Test
    fun `the extra map starts at 100 dpi on the cluster and 160 dpi in an app's tile`() {
        assertEquals(100, settings.clusterMapDpi)
        assertEquals(160, settings.tileMapDpi)
        settings.mapTarget = Settings.MAP_TARGET_CLUSTER
        assertEquals(100, settings.extraMapDpi)
        settings.mapTarget = Settings.MAP_TARGET_DASH
        assertEquals(160, settings.extraMapDpi)
    }

    @Test
    fun `each target keeps its own density, and only listed densities are kept`() {
        settings.tileMapDpi = 240
        settings.clusterMapDpi = 80
        settings.tileMapDpi = 90
        assertEquals(240, Settings(context).tileMapDpi)
        assertEquals(80, Settings(context).clusterMapDpi)
    }

    @Test
    fun `a size chosen in percent before is kept as the nearest density`() {
        prefs().edit().putInt("cluster-map-percent", 75).putInt("tile-map-percent", 125).commit()
        assertEquals(120, Settings(context).clusterMapDpi)
        assertEquals(200, Settings(context).tileMapDpi)
    }

    @Test
    fun `a size chosen in 2_2_8-beta15 is kept`() {
        prefs().edit().putInt("cluster-map-scale", 2).commit()
        assertEquals(120, Settings(context).clusterMapDpi)
    }

    /** #86: the cluster map's edges fade into the cluster by default; the battery label is off. */
    @Test
    fun `the cluster map fades at its edges by default, battery at arrival off`() {
        assertFalse(settings.clusterArrivalBattery)
    }

    /** #85: the car's own Android Auto asks the phone for the guidance voice at 48 kHz. */
    @Test
    fun `the guidance voice is asked in high quality by default, with nothing refused`() {
        assertTrue(settings.guidanceHighQuality)
        assertEquals(0, settings.guidanceRefusals)
    }

    @Test
    fun `switching the high-quality voice off or on forgets what the phone refused`() {
        settings.guidanceRefusals = 2
        assertEquals(2, Settings(context).guidanceRefusals)
        settings.guidanceHighQuality = false
        assertFalse(settings.guidanceHighQuality)
        assertEquals(0, settings.guidanceRefusals)
        settings.guidanceRefusals = 2
        settings.guidanceHighQuality = true
        assertEquals(0, settings.guidanceRefusals)
    }

    /** The night modes by time, light sensor, brightness and place were removed: 3, 4, 5 and 7. */
    @Test
    fun `a night mode kept from a removed mode or unknown reads as like the car`() {
        assertEquals(Settings.NightMode.AUTO, settings.nightMode)
        for (stored in listOf(3, 4, 5, 7, 9, -1)) {
            prefs().edit().putInt("night-mode", stored).commit()
            assertEquals(Settings.NightMode.AUTO, settings.nightMode)
        }
    }

    @Test
    fun `the night modes that remain keep their stored values`() {
        val kept = mapOf(0 to Settings.NightMode.AUTO, 1 to Settings.NightMode.DAY, 2 to Settings.NightMode.NIGHT,
            6 to Settings.NightMode.CAR_SIGNAL, 8 to Settings.NightMode.SUN)
        for ((stored, mode) in kept) {
            prefs().edit().putInt("night-mode", stored).commit()
            assertEquals(mode, settings.nightMode)
            assertEquals(stored, mode.value)
        }
        assertEquals(kept.values.toSet(), Settings.NightMode.values().toSet())
    }
}
