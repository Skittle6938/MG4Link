package com.andrerinas.openheadunit.connection

/**
 * Pure rules for connecting outbound to Android Auto's Head Unit Server over the phone's Wi-Fi
 * hotspot (port 5277). Bypasses both the car's Bluetooth RFCOMM session limit (SWI165 R11,
 * SWI68 R46, SWI69 R21, SWI131 R05) and SWI133's `arp_ignore=8` inbound block.
 */
object PhoneHotspotPolicy {
    /** Default TCP port listened on by Android Auto's developer Head Unit Server. */
    const val HEAD_UNIT_SERVER_PORT = 5277

    /** TCP connect timeout per probe attempt. */
    const val CONNECT_TIMEOUT_MS = 2_000

    /** Progressive backoff between failed connect attempts (e.g. home Wi-Fi or server off). */
    val BACKOFF_MS = longArrayOf(3_000L, 5_000L, 10_000L, 15_000L)

    fun backoffDelayMs(attempt: Int): Long =
        BACKOFF_MS[attempt.coerceIn(0, BACKOFF_MS.lastIndex)]

    /**
     * Converts Android's little-endian [android.net.DhcpInfo.gateway] integer to dotted IPv4.
     * Returns null for 0 or loopback addresses.
     */
    fun ipv4FromLittleEndianInt(ipInt: Int): String? {
        if (ipInt == 0) return null
        val b0 = ipInt and 0xFF
        val b1 = (ipInt ushr 8) and 0xFF
        val b2 = (ipInt ushr 16) and 0xFF
        val b3 = (ipInt ushr 24) and 0xFF
        val candidate = "$b0.$b1.$b2.$b3"
        return candidate.takeIf(::isUsableGateway)
    }

    /** Returns true when [ip] is a syntactically valid non-zero, non-loopback IPv4 address. */
    fun isUsableGateway(ip: String?): Boolean {
        val trimmed = ip?.trim() ?: return false
        if (trimmed.isEmpty() || trimmed == "0.0.0.0") return false
        val parts = trimmed.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { part ->
            if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return false
            part.toInt().also { if (it !in 0..255) return false }
        }
        return octets[0] != 0 && octets[0] != 127
    }

    fun shouldAttemptConnect(
        enabled: Boolean,
        isBusy: Boolean,
        isUsbPreempting: Boolean,
        userExited: Boolean,
        inCooldown: Boolean,
        climateHeld: Boolean
    ): Boolean =
        enabled &&
            !isBusy &&
            !isUsbPreempting &&
            !userExited &&
            !inCooldown &&
            !climateHeld

    data class SavedWifiNetwork(val ssid: String, val networkId: Int)
    data class ScannedWifiNetwork(val ssid: String, val level: Int)

    fun normalizeSsid(raw: String?): String? {
        val trimmed = raw?.trim()?.removeSurrounding("\"")?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.equals("<unknown ssid>", ignoreCase = true)) return null
        return trimmed
    }

    /**
     * Picks the strongest saved known Android Auto phone hotspot currently in range when the car's
     * Wi-Fi is not already connected to one of them. Returns null if no switch is needed.
     */
    fun preferredHotspotNetworkId(
        knownSsids: Set<String>,
        currentSsid: String?,
        saved: List<SavedWifiNetwork>,
        scanned: List<ScannedWifiNetwork>
    ): Int? {
        val normalizedKnown = knownSsids.mapNotNull(::normalizeSsid).toSet()
        if (normalizedKnown.isEmpty()) return null
        val currentNormalized = normalizeSsid(currentSsid)
        if (currentNormalized != null && currentNormalized in normalizedKnown) return null
        val savedBySsid = saved
            .filter { it.networkId >= 0 }
            .mapNotNull { entry -> normalizeSsid(entry.ssid)?.let { it to entry.networkId } }
            .toMap()
        return scanned
            .mapNotNull { scan ->
                val ssid = normalizeSsid(scan.ssid) ?: return@mapNotNull null
                if (ssid !in normalizedKnown) return@mapNotNull null
                val netId = savedBySsid[ssid] ?: return@mapNotNull null
                netId to scan.level
            }
            .maxByOrNull { it.second }
            ?.first
    }
}
