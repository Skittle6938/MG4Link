package com.mg4play.carplay.protocol.network

import com.mg4play.carplay.settings.Mg4PlaySettings
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Mg4OneRadioPolicyTest {

    @Test
    fun `shouldRecordStationPaused records only when station was active and disable succeeded`() {
        assertTrue(Mg4OneRadioPolicy.shouldRecordStationPaused(wasActive = true, disableSucceeded = true))
        assertFalse(Mg4OneRadioPolicy.shouldRecordStationPaused(wasActive = false, disableSucceeded = true))
        assertFalse(Mg4OneRadioPolicy.shouldRecordStationPaused(wasActive = true, disableSucceeded = false))
        assertFalse(Mg4OneRadioPolicy.shouldRecordStationPaused(wasActive = false, disableSucceeded = false))
    }

    @Test
    fun `mayStartAccessPoint blocks while Wi-Fi client is busy`() {
        assertFalse(Mg4OneRadioPolicy.mayStartAccessPoint(clientBusy = true))
        assertTrue(Mg4OneRadioPolicy.mayStartAccessPoint(clientBusy = false))
    }

    @Test
    fun `shouldRestoreStation restores only when paused by us and AP is down with no start in flight`() {
        assertTrue(
            Mg4OneRadioPolicy.shouldRestoreStation(
                wasPaused = true,
                apUp = false,
                startInFlight = false,
            ),
        )
        assertFalse(
            Mg4OneRadioPolicy.shouldRestoreStation(
                wasPaused = false,
                apUp = false,
                startInFlight = false,
            ),
        )
        assertFalse(
            Mg4OneRadioPolicy.shouldRestoreStation(
                wasPaused = true,
                apUp = true,
                startInFlight = false,
            ),
        )
        assertFalse(
            Mg4OneRadioPolicy.shouldRestoreStation(
                wasPaused = true,
                apUp = false,
                startInFlight = true,
            ),
        )
        assertFalse(
            Mg4OneRadioPolicy.shouldRestoreStation(
                wasPaused = true,
                apUp = true,
                startInFlight = true,
            ),
        )
        assertFalse(
            Mg4OneRadioPolicy.shouldRestoreStation(
                wasPaused = false,
                apUp = true,
                startInFlight = false,
            ),
        )
        assertFalse(
            Mg4OneRadioPolicy.shouldRestoreStation(
                wasPaused = false,
                apUp = false,
                startInFlight = true,
            ),
        )
        assertFalse(
            Mg4OneRadioPolicy.shouldRestoreStation(
                wasPaused = false,
                apUp = true,
                startInFlight = true,
            ),
        )
    }

    @Test
    fun `shouldClearStationPaused clears when station is already active or re-enable succeeded`() {
        assertTrue(Mg4OneRadioPolicy.shouldClearStationPaused(alreadyActive = true, enableSucceeded = false))
        assertTrue(Mg4OneRadioPolicy.shouldClearStationPaused(alreadyActive = false, enableSucceeded = true))
        assertTrue(Mg4OneRadioPolicy.shouldClearStationPaused(alreadyActive = true, enableSucceeded = true))
        assertFalse(Mg4OneRadioPolicy.shouldClearStationPaused(alreadyActive = false, enableSucceeded = false))
    }

    @Test
    fun `needs5GhzRestart never requests restart when AP is down`() {
        assertFalse(
            Mg4OneRadioPolicy.needs5GhzRestart(
                apUp = false,
                storedBand = Mg4OneRadioPolicy.LEGACY_BAND_2GHZ,
                storedChannel = 7,
                pausedStation = true,
            ),
        )
        assertFalse(
            Mg4OneRadioPolicy.needs5GhzRestart(
                apUp = false,
                storedBand = null,
                storedChannel = null,
                pausedStation = false,
            ),
        )
    }

    @Test
    fun `needs5GhzRestart restarts when station was paused even if stored config is 5 GHz`() {
        assertTrue(
            Mg4OneRadioPolicy.needs5GhzRestart(
                apUp = true,
                storedBand = Mg4OneRadioPolicy.LEGACY_BAND_5GHZ,
                storedChannel = 36,
                pausedStation = true,
            ),
        )
        assertTrue(
            Mg4OneRadioPolicy.needs5GhzRestart(
                apUp = true,
                storedBand = Mg4OneRadioPolicy.LEGACY_BAND_5GHZ,
                storedChannel = 0,
                pausedStation = true,
            ),
        )
    }

    @Test
    fun `needs5GhzRestart leaves live 5 GHz AP untouched only when pinned to UNII-1`() {
        for (channel in Mg4PlaySettings.ALLOWED_WIFI_CHANNELS) {
            assertFalse(
                "Expected live 5 GHz AP on channel $channel to stay untouched",
                Mg4OneRadioPolicy.needs5GhzRestart(
                    apUp = true,
                    storedBand = Mg4OneRadioPolicy.LEGACY_BAND_5GHZ,
                    storedChannel = channel,
                    pausedStation = false,
                ),
            )
        }
    }

    @Test
    fun `needs5GhzRestart restarts live 5 GHz AP when stored channel is 0 (Auto)`() {
        // Android 9 MG4 picks a random 5 GHz channel when apChannel == 0 while 0x5703/0x4301
        // advertise a concrete UNII-1 channel; force a pinned UNII-1 restart.
        assertTrue(
            Mg4OneRadioPolicy.needs5GhzRestart(
                apUp = true,
                storedBand = Mg4OneRadioPolicy.LEGACY_BAND_5GHZ,
                storedChannel = 0,
                pausedStation = false,
            ),
        )
    }

    @Test
    fun `hotspot interface matcher excludes MediaTek apcli station interfaces`() {
        assertTrue(CarHotspotStatus.isHotspotInterface("ap0"))
        assertTrue(CarHotspotStatus.isHotspotInterface("swlan0"))
        assertTrue(CarHotspotStatus.isHotspotInterface("softap0"))
        assertFalse(CarHotspotStatus.isHotspotInterface("apcli0"))
        assertFalse(CarHotspotStatus.isHotspotInterface("apcli1"))
        assertFalse(CarHotspotStatus.isHotspotInterface("wlan0"))
    }

    @Test
    fun `needs5GhzRestart restarts live AP on 2_4 GHz band or pinned non-UNII-1 or unreadable config`() {
        // Explicit 2.4 GHz band
        assertTrue(
            Mg4OneRadioPolicy.needs5GhzRestart(
                apUp = true,
                storedBand = Mg4OneRadioPolicy.LEGACY_BAND_2GHZ,
                storedChannel = 0,
                pausedStation = false,
            ),
        )
        assertTrue(
            Mg4OneRadioPolicy.needs5GhzRestart(
                apUp = true,
                storedBand = Mg4OneRadioPolicy.LEGACY_BAND_2GHZ,
                storedChannel = 36,
                pausedStation = false,
            ),
        )
        // MG4 default pinned 2.4 GHz channel 7 despite apBand=1
        assertTrue(
            Mg4OneRadioPolicy.needs5GhzRestart(
                apUp = true,
                storedBand = Mg4OneRadioPolicy.LEGACY_BAND_5GHZ,
                storedChannel = 7,
                pausedStation = false,
            ),
        )
        // DFS / UNII-3 channels outside 36..48
        assertTrue(
            Mg4OneRadioPolicy.needs5GhzRestart(
                apUp = true,
                storedBand = Mg4OneRadioPolicy.LEGACY_BAND_5GHZ,
                storedChannel = 52,
                pausedStation = false,
            ),
        )
        assertTrue(
            Mg4OneRadioPolicy.needs5GhzRestart(
                apUp = true,
                storedBand = Mg4OneRadioPolicy.LEGACY_BAND_5GHZ,
                storedChannel = 149,
                pausedStation = false,
            ),
        )
        // Unreadable band or channel
        assertTrue(
            Mg4OneRadioPolicy.needs5GhzRestart(
                apUp = true,
                storedBand = null,
                storedChannel = null,
                pausedStation = false,
            ),
        )
        assertTrue(
            Mg4OneRadioPolicy.needs5GhzRestart(
                apUp = true,
                storedBand = Mg4OneRadioPolicy.LEGACY_BAND_5GHZ,
                storedChannel = null,
                pausedStation = false,
            ),
        )
    }
}
