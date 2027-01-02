/*
 * Derived from shilapi/xcertplay & fatihdonmezdev/DiPlay-MG4 (GPL-3.0).
 * Adapted for MG4Play (AGPL-3.0) with MG4 defaults (port 7001, 48 kHz DSP, mic uplink).
 */
package com.mg4play.carplay.protocol.airplay

/** Display insets in pixels, used for CarPlay viewArea and safeArea declarations. */
data class AirPlayInsets(
    val top: Int = 0,
    val bottom: Int = 0,
    val left: Int = 0,
    val right: Int = 0,
)

/** One display advertised to the phone in /info. */
data class AirPlayDisplayConfig(
    val widthPixels: Int,
    val heightPixels: Int,
    val widthPhysicalMm: Int? = null,
    val heightPhysicalMm: Int? = null,
    val fps: Int = 60,
    val primaryInputDevice: Int = 1,
    val viewArea: AirPlayInsets? = null,
    val safeArea: AirPlayInsets? = null,
    val safeAreaDrawOutside: Boolean? = null,
    val initialUrl: String? = null,
    /** Display feature bits; null keeps the main-screen default (high-fidelity touch and knobs). */
    val features: Int? = null,
)

/** One OEM homescreen icon. */
data class AirPlayIcon(
    val widthPixels: Int,
    val heightPixels: Int,
    val data: ByteArray,
)

/** Immutable accessory configuration consumed by the AirPlay session server. */
data class AirPlayConfig(
    val deviceName: String,
    val deviceId: String,
    val btMac: String,
    val sourceVersion: String = DEFAULT_SOURCE_VERSION,
    val main: AirPlayDisplayConfig,
    val cluster: AirPlayDisplayConfig? = null,
    val rightHandDrive: Boolean = false,
    /** Default 7001: MG4 SWI68/69/86/131/173 iptables drop TCP 7000 (`arp_update.sh`). */
    val port: Int = DEFAULT_AIRPLAY_PORT,
    val entertainmentSampleRate: Int = 48_000,
    val hevc: Boolean = false,
    val disableAudioOutput: Boolean = false,
    val microphone: Boolean = true,
    val manufacturer: String = "MG",
    val model: String = "MG4Play",
    val oemLabel: String = "MG4",
    val icons: List<AirPlayIcon> = emptyList(),
    val videoInCar: Boolean = false,
    val nightMode: Boolean = false,
) {
    companion object {
        const val DEFAULT_AIRPLAY_PORT = 7001
        const val DEFAULT_SOURCE_VERSION = "220.68"
    }
}
