package com.mg4play.carplay.protocol.network

import com.mg4play.carplay.settings.Mg4PlaySettings

/**
 * Pure-JVM single-radio policy for the MG4's MT6630 Wi-Fi chip.
 *
 * The head unit shares one radio between its Wi-Fi station (`wlan0`) and its SoftAP (`ap0`).
 * Never run both at once: starting the AP while the station is active drags the AP onto the
 * station's 2.4 GHz band/channel, and re-enabling the station while the AP is still up drags the
 * next AP back onto 2.4 GHz and starves wireless CarPlay airtime.
 */
object Mg4OneRadioPolicy {

    /** Hidden `WifiConfiguration.apBand` value for 2.4 GHz on Android < 11. */
    const val LEGACY_BAND_2GHZ: Int = 0

    /** Hidden `WifiConfiguration.apBand` value for 5 GHz on Android < 11. */
    const val LEGACY_BAND_5GHZ: Int = 1

    /** `SoftApConfiguration.BAND_2GHZ` value on Android 11+. */
    const val SOFTAP_BAND_2GHZ: Int = 1

    /** `SoftApConfiguration.BAND_5GHZ` value on Android 11+. */
    const val SOFTAP_BAND_5GHZ: Int = 2

    /** Record that MG4Play paused `wlan0` only when the station was active and disabling succeeded. */
    fun shouldRecordStationPaused(wasActive: Boolean, disableSucceeded: Boolean): Boolean =
        wasActive && disableSucceeded

    /** The SoftAP may start only once the Wi-Fi station is completely off (neither on nor transitioning). */
    fun mayStartAccessPoint(clientBusy: Boolean): Boolean = !clientBusy

    /**
     * Restore `wlan0` only if MG4Play paused it AND the SoftAP is down AND no SoftAP start sweep
     * is currently in flight.
     */
    fun shouldRestoreStation(
        wasPaused: Boolean,
        apUp: Boolean,
        startInFlight: Boolean,
    ): Boolean = wasPaused && !apUp && !startInFlight

    /** Clear the persisted paused flag once `wlan0` is already active or re-enabling succeeded. */
    fun shouldClearStationPaused(alreadyActive: Boolean, enableSucceeded: Boolean): Boolean =
        alreadyActive || enableSucceeded

    /**
     * Returns `true` when an already-running Android 9 SoftAP must be stopped and restarted once
     * on 5 GHz before any iPhone connects:
     * - never if the AP is not currently up (the next start configures 5 GHz directly),
     * - always if we just paused `wlan0` (the running AP may sit on the station's band/channel),
     * - always if the stored band is not 5 GHz (`LEGACY_BAND_5GHZ`),
     * - always if the stored channel is unreadable, `0` (Auto — Android 9 MG4 picks a random 5 GHz
     *   channel when `apChannel == 0`), or pinned outside allowed UNII-1 channels (e.g., MG4's
     *   default pinned 2.4 GHz channel 7 or a DFS channel).
     */
    fun needs5GhzRestart(
        apUp: Boolean,
        storedBand: Int?,
        storedChannel: Int?,
        pausedStation: Boolean,
    ): Boolean {
        if (!apUp) return false
        if (pausedStation) return true
        if (storedBand != LEGACY_BAND_5GHZ) return true
        return storedChannel == null ||
            storedChannel !in Mg4PlaySettings.ALLOWED_WIFI_CHANNELS
    }
}
