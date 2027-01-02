package com.mg4play.carplay.session

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import com.evsuite.hardware.FirmwareInfo
import com.mg4play.carplay.logging.Mg4PlayLog
import com.mg4play.carplay.protocol.network.CarHotspotController
import com.mg4play.carplay.protocol.network.CarHotspotStatus
import com.mg4play.carplay.protocol.network.HotspotInterfaceBssid
import com.mg4play.carplay.protocol.network.Mg4WifiChannelPicker
import com.mg4play.carplay.protocol.transport.Iap2WirelessSecurity
import java.io.File
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface
import java.util.BitSet
import java.util.Locale

/**
 * Pure firmware-aware Wi-Fi addressing policy across all 26 MG4 SWIs.
 *
 * - **SWI132 / SWI133**: IPv4 `INPUT -j REJECT` blocks port 7001 on IPv4 (and SWI133 R32+ sets
 *   `arp_ignore=8`), whereas `ip6tables` leaves `ap0` open. Advertise IPv6 link-local only (with
 *   IPv4 fallback if no IPv6 link-local exists).
 * - **SWI68 / SWI69 / SWI86 / SWI131 / SWI165 / SWI173**: IPv4 port 7001 is open and Android 9's
 *   SoftAP routes clients over its private IPv4 gateway cleanly. Advertise IPv4 only so iOS does
 *   not stall attempting an unreachable `ap0` IPv6 link-local address.
 */
object Mg4NetworkPolicy {

    fun preferIpv6ForWireless(generation: FirmwareInfo.Gen): Boolean =
        generation == FirmwareInfo.Gen.SWI132 || generation == FirmwareInfo.Gen.SWI133

    /**
     * True when the firmware-preferred IP family for wireless CarPlay is already present on `ap0`
     * (IPv6 link-local on SWI132/133; IPv4 on SWI68/69/86/131/165/173).
     */
    fun hasPreferredIpFamily(
        generation: FirmwareInfo.Gen,
        ipv4: String?,
        ipv6Unscoped: String?,
    ): Boolean {
        val cleanV4 = ipv4?.trim()?.takeIf { it.isNotEmpty() }
        val cleanV6 = ipv6Unscoped?.substringBefore('%')?.trim()?.takeIf { it.isNotEmpty() }
        return if (preferIpv6ForWireless(generation)) cleanV6 != null else cleanV4 != null
    }

    /** Returns the single reachable IP literal (without `%iface` scope) for iAP2 `0x4301` advertisement. */
    fun selectAdvertisedIps(
        generation: FirmwareInfo.Gen,
        ipv4: String?,
        ipv6Unscoped: String?,
    ): List<String> {
        val cleanV4 = ipv4?.trim()?.takeIf { it.isNotEmpty() }
        val cleanV6 = ipv6Unscoped?.substringBefore('%')?.trim()?.takeIf { it.isNotEmpty() }
        return if (preferIpv6ForWireless(generation)) {
            if (cleanV6 != null) listOf(cleanV6) else listOfNotNull(cleanV4)
        } else {
            if (cleanV4 != null) listOf(cleanV4) else listOfNotNull(cleanV6)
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

    /** Maps Android 9 `WifiConfiguration` auth type (`0=NONE`, `1=WPA_PSK`, `4=WPA2_PSK`, `8=SAE`). */
    fun securityFromLegacyAuthType(authType: Int?, hasPassphrase: Boolean): Iap2WirelessSecurity =
        when (authType) {
            LEGACY_AUTH_NONE -> Iap2WirelessSecurity.NONE
            LEGACY_AUTH_WPA_PSK, LEGACY_AUTH_WPA2_PSK ->
                if (hasPassphrase) Iap2WirelessSecurity.WPA_WPA2 else Iap2WirelessSecurity.NONE
            LEGACY_AUTH_SAE ->
                if (hasPassphrase) Iap2WirelessSecurity.WPA3_ONLY else Iap2WirelessSecurity.NONE
            else -> if (hasPassphrase) Iap2WirelessSecurity.WPA_WPA2 else Iap2WirelessSecurity.NONE
        }

    /** Maps Android 11+ `SoftApConfiguration.getSecurityType()`. */
    fun securityFromSoftApType(securityType: Int?, hasPassphrase: Boolean): Iap2WirelessSecurity =
        when (securityType) {
            SOFTAP_SECURITY_OPEN -> Iap2WirelessSecurity.NONE
            SOFTAP_SECURITY_WPA2_PSK ->
                if (hasPassphrase) Iap2WirelessSecurity.WPA_WPA2 else Iap2WirelessSecurity.NONE
            SOFTAP_SECURITY_WPA3_SAE_TRANSITION ->
                if (hasPassphrase) Iap2WirelessSecurity.WPA3_TRANSITION else Iap2WirelessSecurity.NONE
            SOFTAP_SECURITY_WPA3_SAE ->
                if (hasPassphrase) Iap2WirelessSecurity.WPA3_ONLY else Iap2WirelessSecurity.NONE
            else -> if (hasPassphrase) Iap2WirelessSecurity.WPA_WPA2 else Iap2WirelessSecurity.NONE
        }

    /** Formats a 6-byte hardware address as uppercase colon-separated hex, rejecting unusable values. */
    fun formatUsableMac(bytes: ByteArray?): String? {
        if (!isUsableMac(bytes)) return null
        return bytes!!.joinToString(":") { "%02X".format(Locale.ROOT, it.toInt() and 0xff) }
    }

    /** Parses a MAC string into a normalized uppercase colon-separated string if usable. */
    fun normalizeUsableMac(raw: String?): String? = formatUsableMac(parseUsableMacBytes(raw))

    /** Parses a 6-byte MAC string, returning null for malformed, zero, multicast, or `02:00:00:00:00:00`. */
    fun parseUsableMacBytes(raw: String?): ByteArray? {
        if (raw.isNullOrBlank()) return null
        val parts = raw.trim().replace('-', ':').split(':')
        if (parts.size != 6) return null
        val bytes = ByteArray(6)
        for (i in 0 until 6) {
            val part = parts[i]
            if (part.length != 2) return null
            val v = part.toIntOrNull(16) ?: return null
            bytes[i] = v.toByte()
        }
        return if (isUsableMac(bytes)) bytes else null
    }

    internal fun isUsableMac(bytes: ByteArray?): Boolean {
        if (bytes == null || bytes.size != 6) return false
        if ((bytes[0].toInt() and 0x01) != 0) return false // multicast
        if (bytes.all { it.toInt() == 0 }) return false // all-zero
        if (
            bytes[0].toInt() == 0x02 &&
            bytes[1].toInt() == 0x00 &&
            bytes[2].toInt() == 0x00 &&
            bytes[3].toInt() == 0x00 &&
            bytes[4].toInt() == 0x00 &&
            bytes[5].toInt() == 0x00
        ) {
            return false // Android placeholder 02:00:00:00:00:00
        }
        return true
    }

    fun channelFromBandAndChannel(apBand: Int, apChannel: Int): Int = when {
        apChannel in 1..196 -> apChannel
        apBand == 1 -> DEFAULT_5GHZ_CHANNEL
        else -> DEFAULT_24GHZ_CHANNEL
    }

    /** Maps API 30+ `SoftApConfiguration` band bitmask (`BAND_5GHZ = 2`, dual-band = `3`) & channel. */
    fun channelFromSoftApBandAndChannel(band: Int, channel: Int): Int = when {
        channel in 1..196 -> channel
        (band and SOFTAP_BAND_5GHZ_BIT) != 0 -> DEFAULT_5GHZ_CHANNEL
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
        val lower = name.lowercase(Locale.ROOT)
        // Exclude MediaTek Wi-Fi station interfaces (apcli0, apcli1, ...).
        if (lower.startsWith("apcli")) return false
        return lower.startsWith("ap") ||
            lower.startsWith("swlan") ||
            lower.startsWith("softap") ||
            lower == "wlan1" ||
            lower == "wlan2"
    }

    const val DEFAULT_5GHZ_CHANNEL = 36
    const val DEFAULT_24GHZ_CHANNEL = 6
    const val SOFTAP_BAND_5GHZ_BIT = 2
    const val LEGACY_AUTH_NONE = 0
    const val LEGACY_AUTH_WPA_PSK = 1
    const val LEGACY_AUTH_WPA2_PSK = 4
    const val LEGACY_AUTH_SAE = 8
    const val SOFTAP_SECURITY_OPEN = 0
    const val SOFTAP_SECURITY_WPA2_PSK = 1
    const val SOFTAP_SECURITY_WPA3_SAE_TRANSITION = 2
    const val SOFTAP_SECURITY_WPA3_SAE = 3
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
    val bssidMac: String? = null,
    val hasPreferredIp: Boolean = advertisedIps.isNotEmpty(),
) {
    val hasHotspotCredentials: Boolean
        get() = !ssid.isNullOrBlank() && advertisedIps.isNotEmpty()

    /** True when SSID is present AND the firmware-preferred IP family is assigned on `ap0`. */
    val hasPreferredHotspotCredentials: Boolean
        get() = hasHotspotCredentials && hasPreferredIp

    /** Returns a fresh 6-byte BSSID array suitable for iAP2 `0x5703`, or null if unavailable. */
    fun bssidBytes(): ByteArray? = Mg4NetworkPolicy.parseUsableMacBytes(bssidMac)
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
        val security: Iap2WirelessSecurity,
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
        val apEnabled = CarHotspotStatus.isEnabled(context)
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() }
            .getOrDefault(emptyList())
            .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }

        // Require SoftAP not to be explicitly disabled so a lingering IFF_UP ap0 during teardown
        // or a stuck interface is never published as a live hotspot.
        val apIface = if (apEnabled != false) {
            interfaces.firstOrNull { Mg4NetworkPolicy.isHotspotInterfaceName(it.name) }
        } else {
            null
        }
        val stationIface = interfaces.firstOrNull { it.name.lowercase(Locale.ROOT).startsWith("wlan") }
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
        val hasPreferredIp = Mg4NetworkPolicy.hasPreferredIpFamily(generation, ipv4, ipv6Unscoped)
        val bonjourHost = Mg4NetworkPolicy.selectPrimaryBonjourHost(generation, ipv4, ipv6Scoped)
        // Never pair wlan0's station IP with SoftAP SSID/passphrase while ap0 is still coming up.
        val hotspotSsid = if (isHotspot) apConfig?.ssid?.takeIf { it.isNotBlank() } else null
        val security = if (isHotspot) apConfig?.security ?: Iap2WirelessSecurity.NONE else Iap2WirelessSecurity.NONE
        val hotspotPassphrase = if (isHotspot && security != Iap2WirelessSecurity.NONE) {
            apConfig?.passphrase.orEmpty()
        } else if (isHotspot) {
            ""
        } else {
            null
        }
        val bssidMac = if (apIface != null) readHotspotBssid(apIface) else null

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
            bssidMac = bssidMac,
            hasPreferredIp = hasPreferredIp,
        )
    }

    private fun readHotspotBssid(apIface: NetworkInterface): String? {
        val name = apIface.name
        if (!Mg4NetworkPolicy.isHotspotInterfaceName(name)) return null
        return resolveHotspotBssid(
            ifaceName = name,
            readSysfsMac = { iface ->
                if (!iface.contains('/') && !iface.contains("..")) {
                    runCatching { File("/sys/class/net/$iface/address").readText().trim() }.getOrNull()
                } else {
                    null
                }
            },
            readHardwareBytes = { runCatching { apIface.hardwareAddress }.getOrNull() },
            readIpv6Eui64Mac = { iface -> HotspotInterfaceBssid.read(iface) },
        )
    }

    internal fun resolveHotspotBssid(
        ifaceName: String,
        readSysfsMac: (String) -> String?,
        readHardwareBytes: () -> ByteArray?,
        readIpv6Eui64Mac: (String) -> String?,
    ): String? {
        if (!Mg4NetworkPolicy.isHotspotInterfaceName(ifaceName)) return null
        // 1) Preferred: direct sysfs MAC address (works even when IPv6 is absent or RFC 7217 opaque).
        readSysfsMac(ifaceName)
            ?.let(Mg4NetworkPolicy::normalizeUsableMac)
            ?.let { return it }
        // 2) Fallback: Java NetworkInterface.hardwareAddress.
        readHardwareBytes()
            ?.let(Mg4NetworkPolicy::formatUsableMac)
            ?.let { return it }
        // 3) Fallback: reverse modified EUI-64 from ap0's IPv6 link-local address.
        readIpv6Eui64Mac(ifaceName)
            ?.let(Mg4NetworkPolicy::normalizeUsableMac)
            ?.let { return it }
        return null
    }

    private fun readSystemApConfig(context: Context): SystemApConfig? {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val cfg = wm.javaClass.getMethod("getSoftApConfiguration").invoke(wm) ?: return@runCatching null
                val ssid = Mg4NetworkPolicy.unquote(cfg.javaClass.getMethod("getSsid").invoke(cfg) as? String)
                val rawPass = Mg4NetworkPolicy.unquote(cfg.javaClass.getMethod("getPassphrase").invoke(cfg) as? String)
                val band = runCatching { cfg.javaClass.getMethod("getBand").invoke(cfg) as? Int }
                    .getOrNull() ?: Mg4NetworkPolicy.SOFTAP_BAND_5GHZ_BIT
                val rawChannel = readSoftApChannel(cfg)
                val channel = Mg4NetworkPolicy.channelFromSoftApBandAndChannel(band, rawChannel)
                val secType = runCatching { cfg.javaClass.getMethod("getSecurityType").invoke(cfg) as? Int }.getOrNull()
                val security = Mg4NetworkPolicy.securityFromSoftApType(secType, rawPass.isNotBlank())
                val pass = if (security == Iap2WirelessSecurity.NONE) "" else rawPass
                if (ssid.isNotBlank()) SystemApConfig(ssid, pass, channel, security) else null
            }.getOrNull()?.let { return it }
        }

        // Android 9 MG4 path (`getWifiApConfiguration`).
        return runCatching {
            val cfg = wm.javaClass.getMethod("getWifiApConfiguration").invoke(wm) ?: return@runCatching null
            val ssid = Mg4NetworkPolicy.unquote(cfg.javaClass.getField("SSID").get(cfg) as? String)
            val rawPass = Mg4NetworkPolicy.unquote(cfg.javaClass.getField("preSharedKey").get(cfg) as? String)
            val apBand = runCatching { cfg.javaClass.getField("apBand").getInt(cfg) }.getOrDefault(1)
            val apChannel = runCatching { cfg.javaClass.getField("apChannel").getInt(cfg) }.getOrDefault(0)
            val channel = Mg4NetworkPolicy.channelFromBandAndChannel(apBand, apChannel)
            val authType = readLegacyAuthType(cfg)
            val security = Mg4NetworkPolicy.securityFromLegacyAuthType(authType, rawPass.isNotBlank())
            val pass = if (security == Iap2WirelessSecurity.NONE) "" else rawPass
            if (ssid.isNotBlank()) SystemApConfig(ssid, pass, channel, security) else null
        }.onFailure { err ->
            Mg4PlayLog.w(TAG, "Unable to read WifiApConfiguration: ${err.message}")
        }.getOrNull()
    }

    internal fun readSoftApChannel(cfg: Any): Int {
        // API 31+ exposes getChannels(): SparseIntArray keyed by band bit (2 = 5 GHz).
        val fromMap = runCatching {
            val channels = cfg.javaClass.getMethod("getChannels").invoke(cfg) as? android.util.SparseIntArray
                ?: return@runCatching 0
            val fiveGhz = channels.get(Mg4NetworkPolicy.SOFTAP_BAND_5GHZ_BIT, 0)
            if (fiveGhz in 1..196) return@runCatching fiveGhz
            for (i in 0 until channels.size()) {
                val ch = channels.valueAt(i)
                if (ch in 1..196) return@runCatching ch
            }
            0
        }.getOrDefault(0)
        if (fromMap in 1..196) return fromMap

        return runCatching {
            (cfg.javaClass.getMethod("getChannel").invoke(cfg) as? Int) ?: 0
        }.getOrDefault(0)
    }

    private fun readLegacyAuthType(cfg: Any): Int? {
        val fromMethod = runCatching {
            cfg.javaClass.getMethod("getAuthType").invoke(cfg) as? Int
        }.getOrNull()
        if (fromMethod != null) return fromMethod
        // Fallback if getAuthType() is missing or throws IllegalStateException on multi-bit keyMgmt.
        val keyMgmt = runCatching {
            cfg.javaClass.getField("allowedKeyManagement").get(cfg) as? BitSet
        }.getOrNull() ?: return null
        return when {
            keyMgmt.get(Mg4NetworkPolicy.LEGACY_AUTH_SAE) -> Mg4NetworkPolicy.LEGACY_AUTH_SAE
            keyMgmt.get(Mg4NetworkPolicy.LEGACY_AUTH_WPA2_PSK) -> Mg4NetworkPolicy.LEGACY_AUTH_WPA2_PSK
            keyMgmt.get(Mg4NetworkPolicy.LEGACY_AUTH_WPA_PSK) -> Mg4NetworkPolicy.LEGACY_AUTH_WPA_PSK
            keyMgmt.get(Mg4NetworkPolicy.LEGACY_AUTH_NONE) -> Mg4NetworkPolicy.LEGACY_AUTH_NONE
            else -> null
        }
    }
}
