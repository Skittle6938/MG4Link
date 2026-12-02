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
        assertEquals(15, settings.firstPhoneCallDelaySeconds)
        settings.firstPhoneCallDelaySeconds = 0
        assertEquals(0, settings.firstPhoneCallDelaySeconds)
        settings.firstPhoneCallDelaySeconds = 500
        assertEquals(60, settings.firstPhoneCallDelaySeconds)
    }

    @Test
    fun `the mic records from the default source`() {
        assertEquals(0, settings.micInputSource)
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
    fun `Maps energy model on and trip recording off by default`() {
        assertTrue(settings.mapsEnergyModel)
        assertFalse(settings.tripRecording)
    }

    @Test
    fun `a value set is read back`() {
        settings.micInputSource = 1
        assertEquals(1, Settings(context).micInputSource)
    }

    /** #86: 65 % on the cluster, the first size that leaves Maps room for its arrival bar; 100 % in a tile. */
    @Test
    fun `the extra map starts at 65 % on the cluster and 100 % in an app's tile`() {
        assertEquals(65, settings.clusterMapPercent)
        assertEquals(100, settings.tileMapPercent)
        settings.mapTarget = Settings.MAP_TARGET_CLUSTER
        assertEquals(65, settings.extraMapPercent)
        settings.mapTarget = Settings.MAP_TARGET_DASH
        assertEquals(100, settings.extraMapPercent)
    }

    @Test
    fun `each target keeps its own size, and only listed sizes are kept`() {
        settings.tileMapPercent = 150
        settings.clusterMapPercent = 35
        settings.tileMapPercent = 90
        assertEquals(150, Settings(context).tileMapPercent)
        assertEquals(35, Settings(context).clusterMapPercent)
    }

    @Test
    fun `a size chosen in 2_2_8-beta15 is kept`() {
        prefs().edit().putInt("cluster-map-scale", 2).commit()
        assertEquals(75, Settings(context).clusterMapPercent)
    }

    /** #86: the cluster map's edges fade into the cluster by default; the battery label is off. */
    @Test
    fun `the cluster map fades at its edges by default, battery at arrival off`() {
        assertTrue(settings.clusterEdgeFade)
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
}
