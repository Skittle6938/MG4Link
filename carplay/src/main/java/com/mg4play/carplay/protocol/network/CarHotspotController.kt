/*
 * Derived from shilapi/xcertplay & fatihdonmezdev/DiPlay-MG4 (GPL-3.0).
 * Adapted for MG4Play (AGPL-3.0) with native MG4 MFi 3.0 hardware & SAIC integration.
 */
package com.mg4play.carplay.protocol.network

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import android.provider.Settings
import com.mg4play.carplay.logging.Mg4PlayLog
import java.lang.reflect.Proxy

/**
 * Manages the MG4 head unit's SoftAP with MG4Link's MT6630 single-radio & 5 GHz safety rules:
 * - Disables background Wi-Fi scanning (`wifi_scan_always_enabled = 0`) to prevent Android 9
 *   `WifiNative` / `SupplicantStaIfaceHal` AB-BA deadlocks while SoftAP is active.
 * - Pauses the car's Wi-Fi station (`wlan0`) before starting SoftAP so the single MT6630 radio
 *   cannot drag the AP onto 2.4 GHz, remembering the pause to restore `wlan0` after disconnect.
 * - Applies 5 GHz band + UNII-1 channel (`36–48`) without ever overwriting saved SSID/passphrase.
 * - Never reconfigures a live 5 GHz AP mid-session.
 */
object CarHotspotController {

    private const val TAG = "MG4PlayHotspot"
    private const val PREFS_STATE = "mg4play_hotspot_state"
    private const val KEY_STATION_PAUSED = "station-paused-for-5ghz"

    private const val WIFI_AP_STATE_ENABLING = 12
    private const val WIFI_AP_STATE_ENABLED = 13
    private const val TETHERING_WIFI = 0

    private const val AP_STATE_TIMEOUT_MS = 6_000L
    private const val ENABLING_AP_GRACE_MS = 10_000L
    private const val RESTART_SETTLE_MS = 2_000L

    private val hotspotOpLock = Any()
    private val stationLock = Any()
    @Volatile private var startInFlight = false
    private var startGeneration = 0

    /** True while an [enable] sweep is actively bringing the SoftAP up. */
    val isStarting: Boolean get() = startInFlight

    fun enable(context: Context): Boolean = synchronized(hotspotOpLock) {
        enableLocked(context)
    }

    private fun enableLocked(context: Context): Boolean {
        // Prevent Android 9 WifiNative/SupplicantStaIfaceHal AB-BA deadlock triggered by
        // ScanOnlyModeManager racing wpa_supplicant while SoftAP is running.
        runCatching {
            Settings.Global.putInt(
                context.contentResolver,
                "wifi_scan_always_enabled",
                0,
            )
        }
        if (isApUp(context)) {
            Mg4PlayLog.i(TAG, "MG hotspot already enabled; leaving running AP untouched")
            return true
        }

        val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
        if (wifi == null) {
            Mg4PlayLog.w(TAG, "MG hotspot enable failed: WifiManager unavailable")
            return false
        }

        val myGeneration = synchronized(stationLock) {
            startInFlight = true
            startGeneration
        }

        val cancelCheck = { isStartCancelled(myGeneration) }
        try {
            // Single-radio MT6630: pause car Wi-Fi station before bringing SoftAP up, or the AP
            // follows wlan0's channel and lands on 2.4 GHz.
            if (!cancelCheck() && isStationActive(wifi)) {
                pauseStation(context, cancelCheck)
            }
            if (!cancelCheck() && wifi.wifiState == WifiManager.WIFI_STATE_DISABLING) {
                val deadline = System.currentTimeMillis() + AP_STATE_TIMEOUT_MS
                while (
                    wifi.wifiState == WifiManager.WIFI_STATE_DISABLING &&
                    !cancelCheck() &&
                    System.currentTimeMillis() < deadline
                ) {
                    try {
                        Thread.sleep(200)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
            }
            if (cancelCheck()) {
                Mg4PlayLog.i(TAG, "MG hotspot start cancelled while waiting for wlan0 to disable")
                return false
            }
            if (!Mg4OneRadioPolicy.mayStartAccessPoint(isStationBusy(wifi))) {
                Mg4PlayLog.w(
                    TAG,
                    "Car Wi-Fi station still busy after ${AP_STATE_TIMEOUT_MS} ms; aborting SoftAP start to avoid 2.4 GHz",
                )
                return false
            }

            val attempted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                configureModern5Ghz(wifi)
                startViaTetheringManager(context)
            } else {
                val config = configureLegacy5Ghz(context, wifi)
                // WifiManager.setWifiApEnabled was removed in Android 8.0 (API 26); skip it on
                // API 26+ (including MG4 Android 9) to avoid NoSuchMethodException log spam.
                val legacyAccepted = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                    startLegacyWifiAp(wifi, config)
                } else {
                    false
                }
                if (legacyAccepted || hotspotIsStarting(wifi)) {
                    true
                } else {
                    enableViaTetheringService(context)
                }
            }

            if (cancelCheck()) {
                if (attempted) {
                    Mg4PlayLog.i(TAG, "MG hotspot start cancelled after posting start; stopping AP")
                    stopAp(context, wifi)
                }
                return false
            }
            if (!attempted) {
                Mg4PlayLog.w(TAG, "MG hotspot start failed: no start path accepted the request")
                return false
            }

            if (awaitApUp(context, AP_STATE_TIMEOUT_MS, cancelCheck)) {
                return commitStart(context, wifi, myGeneration)
            }

            if (!cancelCheck() && isApEnabling(wifi)) {
                Mg4PlayLog.i(TAG, "MG hotspot still enabling; extending wait by ${ENABLING_AP_GRACE_MS} ms")
                if (awaitApUp(context, ENABLING_AP_GRACE_MS, cancelCheck)) {
                    return commitStart(context, wifi, myGeneration)
                }
            }

            if (cancelCheck()) {
                Mg4PlayLog.i(TAG, "MG hotspot start cancelled while awaiting AP up; stopping AP")
                stopAp(context, wifi)
                return false
            }

            Mg4PlayLog.w(TAG, "MG hotspot start requested but AP did not confirm enabled within timeout")
            return false
        } finally {
            synchronized(stationLock) {
                startInFlight = false
            }
        }
    }

    /**
     * On API < 30, ensures a running SoftAP is not stuck on 2.4 GHz, a pinned 2.4 GHz channel
     * (e.g. channel 7), or a channel inherited from `wlan0` before any iPhone connects.
     *
     * Never reconfigures a live 5 GHz AP mid-session.
     */
    fun ensure5GhzBeforeSession(context: Context, pauseStation: Boolean) {
        ensure5GhzBeforeSessionResult(context, pauseStation)
    }

    /**
     * Internal companion to [ensure5GhzBeforeSession] returning `null` when no restart was needed,
     * or the `Boolean` result of the single 5 GHz [enable] call when a restart was performed.
     */
    internal fun ensure5GhzBeforeSessionResult(context: Context, pauseStation: Boolean): Boolean? {
        return synchronized(hotspotOpLock) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) return@synchronized null
            val myGeneration = synchronized(stationLock) {
                startInFlight = true
                startGeneration
            }
            val cancelCheck = { isStartCancelled(myGeneration) }
            try {
                val pausedStation = if (pauseStation) pauseStation(context, cancelCheck) else false
                if (cancelCheck()) return@synchronized false
                val stored = legacyBandAndChannel(context)
                val apUp = isApUp(context)
                Mg4PlayLog.i(TAG, "ensure5GhzBeforeSession: apUp=$apUp pausedStation=$pausedStation stored=$stored")
                if (!Mg4OneRadioPolicy.needs5GhzRestart(apUp, stored?.first, stored?.second, pausedStation)) {
                    return@synchronized null
                }

                Mg4PlayLog.i(
                    TAG,
                    if (pausedStation) {
                        "Restarting MG hotspot once on 5 GHz so it leaves the car Wi-Fi station's channel"
                    } else {
                        "MG hotspot is up on a 2.4 GHz/pinned config ($stored); restarting once on 5 GHz before connecting"
                    },
                )
                val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
                stopAp(context, wifi)
                val deadline = System.currentTimeMillis() + AP_STATE_TIMEOUT_MS
                while (isApUp(context) && !cancelCheck() && System.currentTimeMillis() < deadline) {
                    try {
                        Thread.sleep(300)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return@synchronized false
                    }
                }
                if (cancelCheck()) return@synchronized false
                val up = enableLocked(context)
                Mg4PlayLog.i(TAG, "5 GHz pre-session restart finished: up=$up stored=${legacyBandAndChannel(context)}")
                up
            } finally {
                synchronized(stationLock) {
                    startInFlight = false
                }
            }
        }
    }

    /** Stops the SoftAP and cancels any in-flight [enable] sweep before returning. */
    fun disable(context: Context): Boolean {
        synchronized(stationLock) {
            startGeneration++
        }
        return synchronized(hotspotOpLock) {
            val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
            stopAp(context, wifi)
        }
    }

    /** Stops the SoftAP, waits [RESTART_SETTLE_MS] for clients to notice, then brings it back up. */
    fun restart(context: Context): Boolean {
        Mg4PlayLog.i(TAG, "Restarting MG hotspot to drop joined client and reapply 5 GHz config")
        synchronized(stationLock) {
            startGeneration++
        }
        return synchronized(hotspotOpLock) {
            val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
            stopAp(context, wifi)
            try {
                Thread.sleep(RESTART_SETTLE_MS)
            } catch (_: InterruptedException) {
                Mg4PlayLog.w(TAG, "Interrupted while MG hotspot was down during restart; bringing it back first")
                val restored = enableLocked(context)
                Thread.currentThread().interrupt()
                return@synchronized restored
            }
            enableLocked(context)
        }
    }

    /**
     * Re-enables the car's Wi-Fi station (`wlan0`) if MG4Play previously paused it, only once
     * the SoftAP is down and no start sweep is in flight.
     */
    fun restorePausedStation(context: Context) {
        synchronized(hotspotOpLock) {
            val prefs = stationPrefs(context)
            val wifi = context.applicationContext.getSystemService(WifiManager::class.java) ?: return
            synchronized(stationLock) {
                val wasPaused = prefs.getBoolean(KEY_STATION_PAUSED, false)
                if (!wasPaused) return
                if (isStationActive(wifi)) {
                    if (Mg4OneRadioPolicy.shouldClearStationPaused(alreadyActive = true, enableSucceeded = false)) {
                        prefs.edit().putBoolean(KEY_STATION_PAUSED, false).apply()
                    }
                    return
                }
            }

            val deadline = System.currentTimeMillis() + AP_STATE_TIMEOUT_MS
            while ((isApUp(context) || startInFlight) && System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(200)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }

            val restored = synchronized(stationLock) {
                val stillPaused = prefs.getBoolean(KEY_STATION_PAUSED, false)
                val apUp = isApUp(context)
                if (!Mg4OneRadioPolicy.shouldRestoreStation(stillPaused, apUp, startInFlight)) {
                    if (stillPaused && (apUp || startInFlight)) {
                        Mg4PlayLog.w(TAG, "MG hotspot still up/starting after ${AP_STATE_TIMEOUT_MS} ms; leaving wlan0 off")
                    }
                    return
                }
                if (isStationActive(wifi)) {
                    if (Mg4OneRadioPolicy.shouldClearStationPaused(alreadyActive = true, enableSucceeded = false)) {
                        prefs.edit().putBoolean(KEY_STATION_PAUSED, false).apply()
                    }
                    return
                }
                @Suppress("DEPRECATION")
                val enabled = runCatching { wifi.setWifiEnabled(true) }.onFailure { err ->
                    Mg4PlayLog.w(TAG, "Unable to restore car Wi-Fi station: ${err.message}")
                }.getOrDefault(false)
                if (Mg4OneRadioPolicy.shouldClearStationPaused(alreadyActive = false, enableSucceeded = enabled)) {
                    prefs.edit().putBoolean(KEY_STATION_PAUSED, false).apply()
                }
                enabled
            }
            Mg4PlayLog.i(TAG, "Restored paused car Wi-Fi station: ok=$restored")
        }
    }

    /** Reads the stored Android 9 SoftAP `(apBand, apChannel)` pair, or `null` on API 30+ / failure. */
    fun legacyBandAndChannel(context: Context): Pair<Int, Int>? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) return null
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java) ?: return null
        return runCatching {
            val config = WifiManager::class.java.getMethod("getWifiApConfiguration").invoke(wifi)
                ?: return@runCatching null
            val band = config.javaClass.getField("apBand").getInt(config)
            val channel = config.javaClass.getField("apChannel").getInt(config)
            band to channel
        }.onFailure { err ->
            Mg4PlayLog.w(TAG, "Unable to read stored legacy AP band/channel: ${err.message}")
        }.getOrNull()
    }

    private fun stationPrefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_STATE, Context.MODE_PRIVATE)

    private fun isStartCancelled(generation: Int): Boolean =
        synchronized(stationLock) { startGeneration != generation }

    private fun isStationActive(wifi: WifiManager): Boolean =
        wifi.isWifiEnabled || wifi.wifiState == WifiManager.WIFI_STATE_ENABLING

    private fun isStationBusy(wifi: WifiManager): Boolean =
        isStationActive(wifi) || wifi.wifiState == WifiManager.WIFI_STATE_DISABLING

    private fun isApUp(context: Context): Boolean = CarHotspotStatus.isEnabled(context) == true

    @Suppress("DEPRECATION")
    private fun pauseStation(context: Context, cancelCheck: () -> Boolean = { false }): Boolean {
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java) ?: return false
        val disabled = synchronized(stationLock) {
            if (cancelCheck()) return false
            val wasActive = isStationActive(wifi)
            if (!wasActive) return false
            val freq = runCatching { wifi.connectionInfo?.frequency ?: -1 }.getOrDefault(-1)
            Mg4PlayLog.i(TAG, "Car Wi-Fi station is on (freq=$freq MHz); pausing wlan0 for 5 GHz SoftAP")
            val ok = runCatching { wifi.setWifiEnabled(false) }.onFailure { err ->
                Mg4PlayLog.w(TAG, "Unable to disable car Wi-Fi station: ${err.message}")
            }.getOrDefault(false)
            if (Mg4OneRadioPolicy.shouldRecordStationPaused(wasActive, ok)) {
                stationPrefs(context).edit().putBoolean(KEY_STATION_PAUSED, true).apply()
            }
            ok
        }
        val deadline = System.currentTimeMillis() + AP_STATE_TIMEOUT_MS
        while (disabled && isStationBusy(wifi) && !cancelCheck() && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(200)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        return disabled
    }

    private fun commitStart(context: Context, wifi: WifiManager, myGeneration: Int): Boolean {
        val committed = synchronized(stationLock) { startGeneration == myGeneration }
        if (!committed) {
            Mg4PlayLog.i(TAG, "MG hotspot came up after disable was requested; turning it back off")
            stopAp(context, wifi)
            return false
        }
        Mg4PlayLog.i(TAG, "MG hotspot is up on 5 GHz (stored=${legacyBandAndChannel(context)})")
        return true
    }

    private fun awaitApUp(
        context: Context,
        timeoutMs: Long,
        cancelCheck: () -> Boolean,
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            if (cancelCheck()) return false
            if (isApUp(context)) return true
            if (System.currentTimeMillis() >= deadline) return false
            try {
                Thread.sleep(150)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun configureLegacy5Ghz(
        context: Context,
        wifi: WifiManager,
    ): android.net.wifi.WifiConfiguration? {
        val config = runCatching {
            WifiManager::class.java
                .getMethod("getWifiApConfiguration")
                .invoke(wifi) as? android.net.wifi.WifiConfiguration
        }.onFailure { err ->
            Mg4PlayLog.w(TAG, "Unable to read legacy SoftAP configuration: ${err.message}")
        }.getOrNull() ?: return null

        // Preserve existing SSID and preSharedKey; only apply 5 GHz band + UNII-1 channel.
        runCatching {
            val bandField = config.javaClass.getField("apBand")
            val channelField = config.javaClass.getField("apChannel")
            val prevBand = bandField.getInt(config)
            val prevChannel = channelField.getInt(config)
            val targetChannel = Mg4WifiChannelPicker.channelForNextStart(context)
            bandField.setInt(config, Mg4OneRadioPolicy.LEGACY_BAND_5GHZ)
            channelField.setInt(config, targetChannel)
            val applied = WifiManager::class.java
                .getMethod("setWifiApConfiguration", android.net.wifi.WifiConfiguration::class.java)
                .invoke(wifi, config) as? Boolean ?: false
            Mg4PlayLog.i(
                TAG,
                "Applied legacy 5 GHz SoftAP config: apBand $prevBand->${Mg4OneRadioPolicy.LEGACY_BAND_5GHZ}, " +
                    "apChannel $prevChannel->$targetChannel (applied=$applied)",
            )
        }.onFailure { err ->
            Mg4PlayLog.w(TAG, "Unable to write 5 GHz band/channel to legacy SoftAP config: ${err.message}")
        }
        return config
    }

    private fun configureModern5Ghz(wifi: WifiManager): Boolean = runCatching {
        val softApConfigClass = Class.forName("android.net.wifi.SoftApConfiguration")
        val existing = wifi.javaClass.getMethod("getSoftApConfiguration").invoke(wifi)
        if (existing == null) {
            Mg4PlayLog.w(TAG, "Existing SoftApConfiguration unreadable; refusing to invent an empty config")
            return@runCatching false
        }
        val builderClass = Class.forName("android.net.wifi.SoftApConfiguration\$Builder")
        val builder = builderClass.getDeclaredConstructor(softApConfigClass).newInstance(existing)
        builderClass.getMethod("setBand", Int::class.javaPrimitiveType)
            .invoke(builder, Mg4OneRadioPolicy.SOFTAP_BAND_5GHZ)
        val updated = builderClass.getMethod("build").invoke(builder)
        val applied = wifi.javaClass
            .getMethod("setSoftApConfiguration", softApConfigClass)
            .invoke(wifi, updated) as? Boolean ?: false
        Mg4PlayLog.i(TAG, "Applied API 30+ 5 GHz SoftApConfiguration (applied=$applied)")
        applied
    }.onFailure { err ->
        Mg4PlayLog.w(TAG, "Unable to apply API 30+ 5 GHz SoftApConfiguration: ${err.message}")
    }.getOrDefault(false)

    @Suppress("DEPRECATION")
    private fun startLegacyWifiAp(
        wifi: WifiManager,
        config: android.net.wifi.WifiConfiguration?,
    ): Boolean = runCatching {
        val enabled = WifiManager::class.java
            .getMethod(
                "setWifiApEnabled",
                android.net.wifi.WifiConfiguration::class.java,
                Boolean::class.javaPrimitiveType,
            )
            .invoke(wifi, config, true) as? Boolean ?: false
        if (enabled) {
            Mg4PlayLog.i(TAG, "MG hotspot enable requested with saved configuration")
        } else {
            Mg4PlayLog.w(TAG, "MG hotspot enable request was rejected")
        }
        enabled
    }.onFailure { error ->
        Mg4PlayLog.w(TAG, "Legacy MG hotspot enable failed", error)
    }.getOrDefault(false)

    private fun stopAp(context: Context, wifi: WifiManager?): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return stopViaTetheringManager(context)
        }
        val legacyStopped = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O && wifi != null) {
            runCatching {
                @Suppress("DEPRECATION")
                val stopped = WifiManager::class.java
                    .getMethod(
                        "setWifiApEnabled",
                        android.net.wifi.WifiConfiguration::class.java,
                        Boolean::class.javaPrimitiveType,
                    )
                    .invoke(wifi, null, false) as? Boolean ?: false
                Mg4PlayLog.i(TAG, "Legacy MG hotspot disable requested: $stopped")
                stopped
            }.onFailure { error ->
                Mg4PlayLog.w(TAG, "Legacy MG hotspot disable failed", error)
            }.getOrDefault(false)
        } else {
            false
        }
        if (legacyStopped) return true
        return disableViaTetheringService(context)
    }

    @SuppressLint("SoonBlockedPrivateApi", "DiscouragedPrivateApi")
    private fun enableViaTetheringService(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) return false
        val connectivity = context.applicationContext
            .getSystemService(ConnectivityManager::class.java) ?: return false
        return runCatching {
            val serviceField = ConnectivityManager::class.java.getDeclaredField("mService")
                .apply { isAccessible = true }
            val service = serviceField.get(connectivity)
                ?: error("Connectivity service unavailable")
            val receiver = object : ResultReceiver(Handler(Looper.getMainLooper())) {
                override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                    if (resultCode == 0) Mg4PlayLog.i(TAG, "MG hotspot started through tethering service")
                    else Mg4PlayLog.w(TAG, "MG hotspot start failed through tethering service: $resultCode")
                }
            }
            val method = service.javaClass.methods.firstOrNull { candidate ->
                candidate.name == "startTethering" &&
                    candidate.parameterTypes.all { type ->
                        type == Int::class.javaPrimitiveType ||
                            type == Boolean::class.javaPrimitiveType ||
                            type == String::class.java ||
                            ResultReceiver::class.java.isAssignableFrom(type)
                    }
            } ?: error("No compatible tethering service method")
            val arguments = method.parameterTypes.map { type ->
                when {
                    type == Int::class.javaPrimitiveType -> TETHERING_WIFI
                    type == Boolean::class.javaPrimitiveType -> false
                    type == String::class.java -> context.packageName
                    ResultReceiver::class.java.isAssignableFrom(type) -> receiver
                    else -> error("Unsupported tethering argument ${type.name}")
                }
            }.toTypedArray()
            method.invoke(service, *arguments)
            Mg4PlayLog.i(TAG, "MG hotspot start requested through tethering service")
            true
        }.onFailure { error ->
            Mg4PlayLog.w(TAG, "MG hotspot fallback failed", error)
        }.getOrDefault(false)
    }

    @SuppressLint("SoonBlockedPrivateApi", "DiscouragedPrivateApi")
    private fun disableViaTetheringService(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) return false
        val connectivity = context.applicationContext
            .getSystemService(ConnectivityManager::class.java) ?: return false

        val cmStopped = runCatching {
            val stopMethod = connectivity.javaClass.methods.firstOrNull {
                it.name == "stopTethering" &&
                    it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == Int::class.javaPrimitiveType
            } ?: return@runCatching false
            stopMethod.isAccessible = true
            stopMethod.invoke(connectivity, TETHERING_WIFI)
            Mg4PlayLog.i(TAG, "MG hotspot stop requested through ConnectivityManager")
            true
        }.getOrDefault(false)
        if (cmStopped) return true

        return runCatching {
            val serviceField = ConnectivityManager::class.java.getDeclaredField("mService")
                .apply { isAccessible = true }
            val service = serviceField.get(connectivity)
                ?: error("Connectivity service unavailable")
            val method = service.javaClass.methods.firstOrNull { candidate ->
                candidate.name == "stopTethering" &&
                    candidate.parameterTypes.isNotEmpty() &&
                    candidate.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    candidate.parameterTypes.all { type ->
                        type == Int::class.javaPrimitiveType || type == String::class.java
                    }
            } ?: error("No compatible stopTethering method")
            val arguments = method.parameterTypes.map { type ->
                when (type) {
                    Int::class.javaPrimitiveType -> TETHERING_WIFI
                    String::class.java -> context.packageName
                    else -> error("Unsupported stopTethering argument ${type.name}")
                }
            }.toTypedArray()
            method.invoke(service, *arguments)
            Mg4PlayLog.i(TAG, "MG hotspot stop requested through tethering service")
            true
        }.onFailure { error ->
            Mg4PlayLog.w(TAG, "MG hotspot stop fallback failed", error)
        }.getOrDefault(false)
    }

    @SuppressLint("WrongConstant")
    private fun startViaTetheringManager(context: Context): Boolean = runCatching {
        val tm = context.getSystemService("tethering") ?: return@runCatching false
        val overloads = tm.javaClass.methods.filter {
            it.name == "startTethering" && it.parameterTypes.size == 3
        }
        val byType = overloads.firstOrNull { it.parameterTypes[0] == Int::class.javaPrimitiveType }
        val byRequest = overloads.firstOrNull { it.parameterTypes[0].name.endsWith("TetheringRequest") }
        val method = byType ?: byRequest ?: return@runCatching false
        val callbackType = method.parameterTypes[2]
        if (!callbackType.isInterface) return@runCatching false
        val callback = Proxy.newProxyInstance(
            callbackType.classLoader,
            arrayOf(callbackType),
        ) { proxy, cbMethod, args ->
            when (cbMethod.name) {
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.getOrNull(0)
                "toString" -> "${callbackType.simpleName}(no-op)"
                else -> null
            }
        }
        val firstArg: Any = if (method === byType) {
            TETHERING_WIFI
        } else {
            val builderClass = Class.forName("android.net.TetheringManager\$TetheringRequest\$Builder")
            val builder = builderClass.getConstructor(Int::class.javaPrimitiveType)
                .newInstance(TETHERING_WIFI)
            builderClass.getMethod("build").invoke(builder) ?: return@runCatching false
        }
        method.invoke(tm, firstArg, context.mainExecutor, callback)
        Mg4PlayLog.i(TAG, "MG hotspot start requested through TetheringManager")
        true
    }.onFailure { err ->
        Mg4PlayLog.w(TAG, "TetheringManager start failed: ${err.message}")
    }.getOrDefault(false)

    @SuppressLint("WrongConstant")
    private fun stopViaTetheringManager(context: Context): Boolean = runCatching {
        val tm = context.getSystemService("tethering") ?: return@runCatching false
        val stopMethod = tm.javaClass.methods.firstOrNull {
            it.name == "stopTethering" &&
                it.parameterTypes.size == 1 &&
                it.parameterTypes[0] == Int::class.javaPrimitiveType
        } ?: return@runCatching false
        stopMethod.invoke(tm, TETHERING_WIFI)
        Mg4PlayLog.i(TAG, "MG hotspot stop requested through TetheringManager")
        true
    }.onFailure { err ->
        Mg4PlayLog.w(TAG, "TetheringManager stop failed: ${err.message}")
    }.getOrDefault(false)

    private fun isApEnabling(wifi: WifiManager): Boolean = runCatching {
        WifiManager::class.java.getMethod("getWifiApState").invoke(wifi) as? Int == WIFI_AP_STATE_ENABLING
    }.getOrDefault(false)

    private fun hotspotIsStarting(wifi: WifiManager): Boolean = runCatching {
        val state = WifiManager::class.java.getMethod("getWifiApState").invoke(wifi) as Int
        state == WIFI_AP_STATE_ENABLING || state == WIFI_AP_STATE_ENABLED
    }.getOrDefault(false)
}
