package com.mg4play.carplay.protocol.network

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.os.SystemClock
import android.util.Log
import com.mg4play.carplay.settings.Mg4PlaySettings

/**
 * Selects the 5 GHz UNII-1 channel (`36`, `40`, `44`, `48`) for the MG4 SoftAP.
 *
 * Only non-DFS channels 36–48 are used: legal indoors and outdoors across Europe without a
 * 60-second radar check. Auto mode never blocks start-up on a fresh 5 GHz scan; it scores cached
 * scan results younger than [MAX_SCAN_AGE_MS] and requests a background scan for the next start.
 */
object Mg4WifiChannelPicker {

    /** Pure-JVM representation of a Wi-Fi scan observation for channel congestion scoring. */
    data class ChannelObservation(
        val frequencyMhz: Int,
        val levelDbm: Int,
        val channelWidth: Int = WIDTH_20MHZ,
        val ageMs: Long = 0L,
    )

    val CHANNELS: List<Int> = Mg4PlaySettings.ALLOWED_WIFI_CHANNELS

    const val MAX_SCAN_AGE_MS: Long = 10 * 60_000L
    const val UNII1_MIN_FREQ_MHZ: Int = 5170
    const val UNII1_MAX_FREQ_MHZ: Int = 5250

    /** Matches `ScanResult.CHANNEL_WIDTH_*` integer constants for pure-JVM testability. */
    const val WIDTH_20MHZ: Int = 0
    const val WIDTH_40MHZ: Int = 1
    const val WIDTH_80MHZ: Int = 2
    const val WIDTH_160MHZ: Int = 3
    const val WIDTH_80MHZ_PLUS_MHZ: Int = 4

    private const val TAG = "MG4PlayWifiChannel"

    /**
     * Pure-JVM congestion scorer: returns the least-busy channel in [channels], or `null` if
     * [channels] is empty or no observation in [entries] is fresher than [MAX_SCAN_AGE_MS].
     * Ties keep the lower (earlier) channel.
     */
    fun pickLeastBusyChannel(
        entries: List<ChannelObservation>,
        channels: List<Int> = CHANNELS,
    ): Int? {
        val scores = scoreChannels(entries, channels) ?: return null
        return channels.minByOrNull { scores.getValue(it) }
    }

    internal fun scoreChannels(
        entries: List<ChannelObservation>,
        channels: List<Int> = CHANNELS,
    ): Map<Int, Double>? {
        if (channels.isEmpty()) return null
        val fresh = entries.filter { it.ageMs <= MAX_SCAN_AGE_MS }
        if (fresh.isEmpty()) return null
        val scores = channels.associateWith { 0.0 }.toMutableMap()
        for (entry in fresh) {
            if (entry.frequencyMhz !in UNII1_MIN_FREQ_MHZ..UNII1_MAX_FREQ_MHZ) continue
            val weight = weightForRssi(entry.levelDbm)
            for (ch in occupiedChannels(entry.frequencyMhz, entry.channelWidth)) {
                scores[ch]?.let { scores[ch] = it + weight }
            }
        }
        return scores
    }

    /** -90 dBm counts for 1.0, -50 dBm for 5.0; clamped to `[0.5, 6.0]`. */
    internal fun weightForRssi(levelDbm: Int): Double =
        ((levelDbm + 100) / 10.0).coerceIn(0.5, 6.0)

    /** Returns the 20 MHz channel numbers spanned by a network at [frequencyMhz] and [channelWidth]. */
    internal fun occupiedChannels(frequencyMhz: Int, channelWidth: Int): List<Int> {
        val primary = (frequencyMhz - 5000) / 5
        val span = when (channelWidth) {
            WIDTH_40MHZ -> 2
            WIDTH_80MHZ -> 4
            WIDTH_160MHZ, WIDTH_80MHZ_PLUS_MHZ -> 8
            else -> 1
        }
        if (span == 1) return listOf(primary)
        // Blocks are aligned on channel 36: 36-40 / 44-48 for 40 MHz, 36-48 for 80 MHz, 36-64 for 160 MHz.
        val block = 4 * span
        val start = 36 + Math.floorDiv(primary - 36, block) * block
        return (0 until span).map { start + it * 4 }
    }

    /** Channel to write into the SoftAP configuration before the next start. */
    fun channelForNextStart(context: Context): Int {
        val settings = Mg4PlaySettings(context)
        val fixed = settings.wifiChannel
        if (fixed != 0) return fixed
        val picked = leastBusy(context)
        if (picked != null && picked != settings.wifiAutoChannel) {
            Log.i(TAG, "Auto 5 GHz channel ${settings.wifiAutoChannel} -> $picked")
            settings.wifiAutoChannel = picked
        }
        return settings.wifiAutoChannel
    }

    /** Reads the stored Android 9 `WifiConfiguration.apChannel`, falling back to channel 36. */
    fun configuredChannel(context: Context): Int {
        val stored = CarHotspotController.legacyBandAndChannel(context)?.second ?: 0
        return if (stored in CHANNELS) stored else CHANNELS.first()
    }

    /** Best-effort non-blocking scan refresh for the next Auto channel selection. */
    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    fun scanSoon(context: Context) {
        if (Mg4PlaySettings(context).wifiChannel != 0) return
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java) ?: return
        try {
            val asked = wifi.startScan()
            Log.i(TAG, "Background 5 GHz channel scan requested=$asked")
        } catch (_: SecurityException) {
            Log.w(TAG, "Permission denied requesting background Wi-Fi scan")
        } catch (e: Exception) {
            Log.w(TAG, "Background Wi-Fi scan unavailable: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun leastBusy(context: Context): Int? {
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java) ?: return null
        val results: List<ScanResult> = try {
            wifi.scanResults.orEmpty()
        } catch (_: SecurityException) {
            Log.w(TAG, "Permission denied reading Wi-Fi scan results")
            return null
        } catch (e: Exception) {
            Log.w(TAG, "Unable to read Wi-Fi scan results: ${e.message}")
            return null
        }
        val nowUs = SystemClock.elapsedRealtime() * 1_000L
        val observations = results.map { r ->
            ChannelObservation(
                frequencyMhz = r.frequency,
                levelDbm = r.level,
                channelWidth = r.channelWidth,
                ageMs = (nowUs - r.timestamp) / 1_000L,
            )
        }
        val scores = scoreChannels(observations, CHANNELS)
        if (scores == null) {
            Log.i(TAG, "Scan results empty or older than ${MAX_SCAN_AGE_MS / 60_000} min; keeping last channel")
            return null
        }
        val inBandCount = observations.count {
            it.ageMs <= MAX_SCAN_AGE_MS && it.frequencyMhz in UNII1_MIN_FREQ_MHZ..UNII1_MAX_FREQ_MHZ
        }
        val chosen = CHANNELS.minByOrNull { scores.getValue(it) }
        Log.i(TAG, "$inBandCount networks on 36-48, scores=$scores -> channel $chosen")
        return chosen
    }
}
