package com.mg4play.carplay.session

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import com.evsuite.hardware.FirmwareInfo
import com.mg4play.carplay.logging.Mg4PlayLog
import com.mg4play.carplay.protocol.network.CarHotspotController
import com.mg4play.carplay.protocol.network.CarHotspotStatus
import com.mg4play.carplay.protocol.network.Mg4WifiChannelPicker
import com.mg4play.carplay.protocol.transport.Iap2WirelessSecurity
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface

/**
 * Pure firmware-aware Wi-Fi addressing policy across all 26 MG4 SWIs.
 *
 * - **SWI132 / SWI133**: IPv4 `INPUT -j REJECT` blocks port 7001 on IPv4 (and SWI133 R32+ sets
 *   `arp_ignore=8`), whereas `ip6tables` leaves `ap0` open. Prefer IPv6 link-local first!
 * - **SWI68 / SWI69 / SWI86 / SWI131 / SWI165 / SWI173**: IPv4 port 7001 is open and Android 9's
 *   SoftAP routes clients over its private IPv4 gateway cleanly. Prefer IPv4 first!
 */
object Mg4NetworkPolicy {

    fun preferIpv6ForWireless(generation: FirmwareInfo.Gen): Boolean =
        generation == FirmwareInfo.Gen.SWI132 || generation == FirmwareInfo.Gen.SWI133

    /** Returns ordered IP literals (without `%iface` scope) for iAP2 `0x4301` advertisement. */
    fun selectAdvertisedIps(
        generation: FirmwareInfo.Gen,
        ipv4: String?,
        ipv6Unscoped: String?,
    ): List<String> {
        val cleanV4 = ipv4?.trim()?.takeIf { it.isNotEmpty() }
        val cleanV6 = ipv6Unscoped?.substringBefore('%')?.trim()?.takeIf { it.isNotEmpty() }
        return if (preferIpv6ForWireless(generation)) {
            listOfNotNull(cleanV6, cleanV4)
        } else {
            listOfNotNull(cleanV4, cleanV6)
        }
    }

    /** Returns the primary host address (with `%iface` scope for IPv6) to bind per-interface JmDNS. */
    fun selectPrimaryBonjourHost(
        generation: FirmwareInfo.Gen,
        ipv4: String?,
        ipv6Scoped: String?,
    ): String? {
        val cleanV4 = ipv4?.trim()?.takeIf { it.isNotEmpty() }
        val cleanV6 = ipv6Scoped?.trim()?.takeIf { it.isNotEmpty() }
        return if (preferIpv6ForWireless(generation)) {
            cleanV6 ?: cleanV4
        } else {
            cleanV4 ?: cleanV6
        }
    }

    fun channelFromBandAndChannel(apBand: Int, apChannel: Int): Int = when {
        apChannel in 1..196 -> apChannel
        apBand == 1 -> DEFAULT_5GHZ_CHANNEL
        else -> DEFAULT_24GHZ_CHANNEL
    }

    fun unquote(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        return if (raw.length >= 2 && raw.first() == '"' && raw.last() == '"') {
            raw.substring(1, raw.length - 1)
        } else {
            raw
        }
    }

    fun isHotspotInterfaceName(name: String): Boolean {
        val lower = name.lowercase()
        return lower.startsWith("ap") ||
            lower.startsWith("swlan") ||
            lower.startsWith("softap") ||
            lower == "wlan1" ||
            lower == "wlan2"
    }

    const val DEFAULT_5GHZ_CHANNEL = 36
    const val DEFAULT_24GHZ_CHANNEL = 6
}

/** Snapshot of MG4's active SoftAP (or Wi-Fi station fallback) for wireless CarPlay & Bonjour. */
data class Mg4WifiEndpointSnapshot(
    val interfaceName: String,
    val isHotspotInterface: Boolean,
    val ssid: String?,
    val passphrase: String?,
    val channel: Int,
    val security: Iap2WirelessSecurity,
    val ipv4: String?,
    val ipv6Scoped: String?,
    val ipv6Unscoped: String?,
    val preferredBonjourHost: String?,
    val advertisedIps: List<String>,
) {
    val hasHotspotCredentials: Boolean
        get() = !ssid.isNullOrBlank() && advertisedIps.isNotEmpty()
}

/**
 * Reads MG4's SoftAP configuration & live `ap0` (or `wlan0` fallback) IPv4 + IPv6 link-local
 * addresses without ever mutating a running access point.
 */
object Mg4SoftApManager {

    private const val TAG = "MG4PlaySoftAp"

    private data class SystemApConfig(
        val ssid: String,
        val passphrase: String,
        val channel: Int,
    )

    fun ensureEnabled(context: Context): Boolean = CarHotspotController.enable(context)

    /**
     * Ensures the MG4 SoftAP is running cleanly on 5 GHz before a wireless CarPlay session:
     * restarts a pre-existing 2.4 GHz / station-shared AP once if needed, or brings the AP up if
     * it is currently off.
     */
    fun ensure5GhzReady(context: Context, pauseStation: Boolean = true): Boolean {
        val restarted = CarHotspotController.ensure5GhzBeforeSessionResult(context, pauseStation)
        if (restarted != null) return restarted
        return if (CarHotspotStatus.isEnabled(context) == true) {
            true
        } else {
            CarHotspotController.enable(context)
        }
    }

    fun disable(context: Context): Boolean = CarHotspotController.disable(context)

    fun restart(context: Context): Boolean = CarHotspotController.restart(context)

    fun restorePausedStation(context: Context) = CarHotspotController.restorePausedStation(context)

    fun configuredChannel(context: Context): Int = Mg4WifiChannelPicker.configuredChannel(context)

    fun scanChannelsSoon(context: Context) = Mg4WifiChannelPicker.scanSoon(context)

    fun isEnabled(context: Context): Boolean? = CarHotspotStatus.isEnabled(context)

    fun readSnapshot(
        context: Context,
        generation: FirmwareInfo.Gen = runCatching { FirmwareInfo.getGeneration() }.getOrDefault(FirmwareInfo.Gen.UNKNOWN),
    ): Mg4WifiEndpointSnapshot? {
        val apConfig = readSystemApConfig(context)
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() }
            .getOrDefault(emptyList())
            .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }

        val apIface = interfaces.firstOrNull { Mg4NetworkPolicy.isHotspotInterfaceName(it.name) }
        val stationIface = interfaces.firstOrNull { it.name.lowercase().startsWith("wlan") }
        val chosen = apIface ?: stationIface ?: return null

        val addresses = chosen.inetAddresses.toList()
        val ipv4 = addresses.filterIsInstance<Inet4Address>()
            .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress && !it.isMulticastAddress }
            ?.hostAddress
        val ipv6Addr = addresses.filterIsInstance<Inet6Address>()
            .firstOrNull { it.isLinkLocalAddress }
        val ipv6Unscoped = ipv6Addr?.hostAddress?.substringBefore('%')
        val ipv6Scoped = ipv6Unscoped?.let { "$it%${chosen.name}" }

        val isHotspot = apIface != null
        val advertised = Mg4NetworkPolicy.selectAdvertisedIps(generation, ipv4, ipv6Unscoped)
        val bonjourHost = Mg4NetworkPolicy.selectPrimaryBonjourHost(generation, ipv4, ipv6Scoped)
        // Never pair wlan0's station IP with SoftAP SSID/passphrase while ap0 is still coming up.
        val hotspotSsid = if (isHotspot) apConfig?.ssid?.takeIf { it.isNotBlank() } else null
        val hotspotPassphrase = if (isHotspot) apConfig?.passphrase.orEmpty() else null
        val security = if (!hotspotPassphrase.isNullOrEmpty()) {
            Iap2WirelessSecurity.WPA_WPA2
        } else {
            Iap2WirelessSecurity.NONE
        }

        return Mg4WifiEndpointSnapshot(
            interfaceName = chosen.name,
            isHotspotInterface = isHotspot,
            ssid = hotspotSsid,
            passphrase = hotspotPassphrase,
            channel = apConfig?.channel ?: Mg4NetworkPolicy.DEFAULT_5GHZ_CHANNEL,
            security = security,
            ipv4 = ipv4,
            ipv6Scoped = ipv6Scoped,
            ipv6Unscoped = ipv6Unscoped,
            preferredBonjourHost = bonjourHost,
            advertisedIps = advertised,
        )
    }

    private fun readSystemApConfig(context: Context): SystemApConfig? {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val cfg = wm.javaClass.getMethod("getSoftApConfiguration").invoke(wm) ?: return@runCatching null
                val ssid = Mg4NetworkPolicy.unquote(cfg.javaClass.getMethod("getSsid").invoke(cfg) as? String)
                val pass = Mg4NetworkPolicy.unquote(cfg.javaClass.getMethod("getPassphrase").invoke(cfg) as? String)
                val band = runCatching { cfg.javaClass.getMethod("getBand").invoke(cfg) as? Int }.getOrNull() ?: 2
                val channel = if (band == 2) Mg4NetworkPolicy.DEFAULT_5GHZ_CHANNEL else Mg4NetworkPolicy.DEFAULT_24GHZ_CHANNEL
                if (ssid.isNotBlank()) SystemApConfig(ssid, pass, channel) else null
            }.getOrNull()?.let { return it }
        }

        // Android 9 MG4 path (`getWifiApConfiguration`).
        return runCatching {
            val cfg = wm.javaClass.getMethod("getWifiApConfiguration").invoke(wm) ?: return@runCatching null
            val ssid = Mg4NetworkPolicy.unquote(cfg.javaClass.getField("SSID").get(cfg) as? String)
            val pass = Mg4NetworkPolicy.unquote(cfg.javaClass.getField("preSharedKey").get(cfg) as? String)
            val apBand = runCatching { cfg.javaClass.getField("apBand").getInt(cfg) }.getOrDefault(1)
            val apChannel = runCatching { cfg.javaClass.getField("apChannel").getInt(cfg) }.getOrDefault(0)
            val channel = Mg4NetworkPolicy.channelFromBandAndChannel(apBand, apChannel)
            if (ssid.isNotBlank()) SystemApConfig(ssid, pass, channel) else null
        }.onFailure { err ->
            Mg4PlayLog.w(TAG, "Unable to read WifiApConfiguration: ${err.message}")
        }.getOrNull()
    }
}
