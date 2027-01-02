package com.mg4play.carplay.settings

import android.app.Application
import android.content.Context
import com.mg4play.carplay.protocol.airplay.CarPlayClusterDisplay
import com.mg4play.carplay.protocol.airplay.CarPlaySize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class Mg4PlaySettingsTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences(Mg4PlaySettings.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun `defaults match MG4Play baseline`() {
        val settings = Mg4PlaySettings(context)

        assertTrue(settings.wirelessEnabled)
        assertTrue(settings.autoConnectOnBluetooth)
        assertEquals(0, settings.wifiChannel)
        assertEquals(Mg4PlaySettings.DEFAULT_WIFI_CHANNEL, settings.wifiAutoChannel)
        assertEquals(Mg4PlaySettings.DEFAULT_STATION_RESTORE_DELAY_SEC, settings.stationRestoreDelaySeconds)
        assertEquals(CarPlaySize.DEFAULT, settings.uiSize)
        assertEquals(Mg4PlaySettings.NightMode.CAR, settings.nightMode)
        assertEquals(Mg4PlaySettings.FullscreenMode.IMMERSIVE, settings.fullscreenMode)
        assertFalse(settings.rightHandDrive)
        assertFalse(settings.carPullDownOverCarPlay)
        assertFalse(settings.clusterMapEnabled)
        assertEquals(Mg4PlaySettings.MapTarget.CLUSTER, settings.mapTarget)
        assertEquals(0, settings.tileWidth)
        assertEquals(0, settings.tileHeight)
        assertEquals(CarPlayClusterDisplay.Content.MAP, settings.clusterMapContent)
        assertTrue(settings.clusterEdgeFade)
        assertFalse(settings.clusterMediaEnabled)
        assertTrue(settings.evTelemetryEnabled)
        assertFalse(settings.showAdvancedSettings)
    }

    @Test
    fun `values persist across fresh Mg4PlaySettings instances`() {
        val writer = Mg4PlaySettings(context)
        writer.wirelessEnabled = false
        writer.autoConnectOnBluetooth = false
        writer.wifiChannel = 44
        writer.wifiAutoChannel = 48
        writer.stationRestoreDelaySeconds = 120
        writer.uiSize = CarPlaySize.LARGE
        writer.nightMode = Mg4PlaySettings.NightMode.NIGHT
        writer.fullscreenMode = Mg4PlaySettings.FullscreenMode.NAV_ONLY
        writer.rightHandDrive = true
        writer.carPullDownOverCarPlay = true
        writer.clusterMapEnabled = true
        writer.mapTarget = Mg4PlaySettings.MapTarget.DASH
        writer.setTileSize(640, 400)
        writer.clusterMapContent = CarPlayClusterDisplay.Content.TURN_CARD
        writer.clusterEdgeFade = false
        writer.clusterMediaEnabled = true
        writer.evTelemetryEnabled = false
        writer.showAdvancedSettings = true

        val reader = Mg4PlaySettings(context)
        assertFalse(reader.wirelessEnabled)
        assertFalse(reader.autoConnectOnBluetooth)
        assertEquals(44, reader.wifiChannel)
        assertEquals(48, reader.wifiAutoChannel)
        assertEquals(120, reader.stationRestoreDelaySeconds)
        assertEquals(CarPlaySize.LARGE, reader.uiSize)
        assertEquals(Mg4PlaySettings.NightMode.NIGHT, reader.nightMode)
        assertEquals(Mg4PlaySettings.FullscreenMode.NAV_ONLY, reader.fullscreenMode)
        assertTrue(reader.rightHandDrive)
        assertTrue(reader.carPullDownOverCarPlay)
        assertTrue(reader.clusterMapEnabled)
        assertEquals(Mg4PlaySettings.MapTarget.DASH, reader.mapTarget)
        assertEquals(640, reader.tileWidth)
        assertEquals(400, reader.tileHeight)
        assertEquals(CarPlayClusterDisplay.Content.TURN_CARD, reader.clusterMapContent)
        assertFalse(reader.clusterEdgeFade)
        assertTrue(reader.clusterMediaEnabled)
        assertFalse(reader.evTelemetryEnabled)
        assertTrue(reader.showAdvancedSettings)
    }

    @Test
    fun `wifiChannel accepts Auto and UNII-1 channels and clamps invalid channels to Auto`() {
        val settings = Mg4PlaySettings(context)
        for (valid in listOf(0, 36, 40, 44, 48)) {
            settings.wifiChannel = valid
            assertEquals(valid, settings.wifiChannel)
        }

        for (invalid in listOf(-1, 1, 6, 7, 38, 52, 100, 149)) {
            settings.wifiChannel = 44
            settings.wifiChannel = invalid
            assertEquals("Expected $invalid to clamp to Auto (0)", 0, settings.wifiChannel)
        }

        // Corrupted preference (e.g. MG4's legacy 2.4 GHz channel 7) also reads back as Auto (0).
        context.getSharedPreferences(Mg4PlaySettings.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt("wifi_channel", 7)
            .commit()
        assertEquals(0, Mg4PlaySettings(context).wifiChannel)
    }

    @Test
    fun `wifiAutoChannel accepts UNII-1 channels and clamps invalid values to default 36`() {
        val settings = Mg4PlaySettings(context)
        for (valid in Mg4PlaySettings.ALLOWED_WIFI_CHANNELS) {
            settings.wifiAutoChannel = valid
            assertEquals(valid, settings.wifiAutoChannel)
        }

        for (invalid in listOf(-1, 0, 6, 7, 52, 149)) {
            settings.wifiAutoChannel = 48
            settings.wifiAutoChannel = invalid
            assertEquals(
                "Expected $invalid to clamp to ${Mg4PlaySettings.DEFAULT_WIFI_CHANNEL}",
                Mg4PlaySettings.DEFAULT_WIFI_CHANNEL,
                settings.wifiAutoChannel,
            )
        }

        context.getSharedPreferences(Mg4PlaySettings.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt("wifi_auto_channel", 149)
            .commit()
        assertEquals(Mg4PlaySettings.DEFAULT_WIFI_CHANNEL, Mg4PlaySettings(context).wifiAutoChannel)
    }

    @Test
    fun `stationRestoreDelaySeconds accepts allowed presets and clamps invalid values to 60s`() {
        val settings = Mg4PlaySettings(context)
        for (valid in Mg4PlaySettings.ALLOWED_STATION_RESTORE_DELAYS) {
            settings.stationRestoreDelaySeconds = valid
            assertEquals(valid, settings.stationRestoreDelaySeconds)
        }

        for (invalid in listOf(-10, 0, 5, 15, 45, 90, 600)) {
            settings.stationRestoreDelaySeconds = 120
            settings.stationRestoreDelaySeconds = invalid
            assertEquals(
                "Expected $invalid to clamp to ${Mg4PlaySettings.DEFAULT_STATION_RESTORE_DELAY_SEC}",
                Mg4PlaySettings.DEFAULT_STATION_RESTORE_DELAY_SEC,
                settings.stationRestoreDelaySeconds,
            )
        }

        context.getSharedPreferences(Mg4PlaySettings.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt("station_restore_delay_sec", 999)
            .commit()
        assertEquals(
            Mg4PlaySettings.DEFAULT_STATION_RESTORE_DELAY_SEC,
            Mg4PlaySettings(context).stationRestoreDelaySeconds,
        )
    }

    @Test
    fun `enum and size lookups fall back safely on unknown stored values`() {
        assertEquals(Mg4PlaySettings.NightMode.CAR, Mg4PlaySettings.NightMode.fromKey(null))
        assertEquals(Mg4PlaySettings.NightMode.CAR, Mg4PlaySettings.NightMode.fromKey("bogus"))
        assertEquals(Mg4PlaySettings.NightMode.DAY, Mg4PlaySettings.NightMode.fromKey("day"))
        assertEquals(Mg4PlaySettings.NightMode.NIGHT, Mg4PlaySettings.NightMode.fromKey("night"))

        assertEquals(Mg4PlaySettings.FullscreenMode.IMMERSIVE, Mg4PlaySettings.FullscreenMode.fromKey(null))
        assertEquals(Mg4PlaySettings.FullscreenMode.IMMERSIVE, Mg4PlaySettings.FullscreenMode.fromKey("bogus"))
        assertEquals(Mg4PlaySettings.FullscreenMode.NAV_ONLY, Mg4PlaySettings.FullscreenMode.fromKey("nav_only"))

        context.getSharedPreferences(Mg4PlaySettings.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString("night_mode", "invalid")
            .putString("fullscreen_mode", "invalid")
            .putString("cluster_map_content", "INVALID_ENUM")
            .putInt("ui_size_mm", 260)
            .commit()

        val settings = Mg4PlaySettings(context)
        assertEquals(Mg4PlaySettings.NightMode.CAR, settings.nightMode)
        assertEquals(Mg4PlaySettings.FullscreenMode.IMMERSIVE, settings.fullscreenMode)
        assertEquals(CarPlayClusterDisplay.Content.MAP, settings.clusterMapContent)
        assertEquals(CarPlaySize.LARGE, settings.uiSize)
    }

    @Test
    fun `resetToDefaults clears stored preferences and returns removed entry count`() {
        val settings = Mg4PlaySettings(context)
        assertEquals(0, settings.resetToDefaults())

        settings.wirelessEnabled = false
        settings.wifiChannel = 48
        settings.stationRestoreDelaySeconds = 300
        settings.nightMode = Mg4PlaySettings.NightMode.DAY
        settings.rightHandDrive = true

        assertEquals(5, settings.resetToDefaults())
        assertEquals(0, settings.resetToDefaults())

        assertTrue(settings.wirelessEnabled)
        assertEquals(0, settings.wifiChannel)
        assertEquals(Mg4PlaySettings.DEFAULT_STATION_RESTORE_DELAY_SEC, settings.stationRestoreDelaySeconds)
        assertEquals(Mg4PlaySettings.NightMode.CAR, settings.nightMode)
        assertFalse(settings.rightHandDrive)
    }

    @Test
    fun `carPullDownOverCarPlay syncs mg4play_car_pulldown to Settings Global and resets cleanly`() {
        val settings = Mg4PlaySettings(context)
        settings.carPullDownOverCarPlay = true
        assertEquals(
            1,
            android.provider.Settings.Global.getInt(
                context.contentResolver,
                Mg4PlaySettings.GLOBAL_CAR_PULL_DOWN,
                -1,
            ),
        )

        settings.carPullDownOverCarPlay = false
        assertEquals(
            0,
            android.provider.Settings.Global.getInt(
                context.contentResolver,
                Mg4PlaySettings.GLOBAL_CAR_PULL_DOWN,
                -1,
            ),
        )

        settings.carPullDownOverCarPlay = true
        settings.resetToDefaults()
        assertEquals(
            0,
            android.provider.Settings.Global.getInt(
                context.contentResolver,
                Mg4PlaySettings.GLOBAL_CAR_PULL_DOWN,
                -1,
            ),
        )
    }
}
