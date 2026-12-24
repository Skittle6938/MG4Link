package com.andrerinas.openheadunit.connection

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.SystemClock
import com.andrerinas.openheadunit.utils.AppLog
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Watches the car's Wi-Fi station (`wlan0`) and opens an outbound TCP connection to Android Auto's
 * Head Unit Server on the Wi-Fi gateway (port 5277).
 *
 * The car's Wi-Fi client stays ON and the car's SoftAP stays OFF. Sockets are bound explicitly to
 * the Wi-Fi [Network] so traffic never routes over the cellular T-Box interface.
 */
class PhoneHotspotClient(
    private val context: Context,
    private val scope: CoroutineScope,
    private val canConnect: () -> Boolean,
    private val onSocketConnected: (Socket) -> Unit,
    private val onServerNotRunning: (() -> Unit)? = null
) {
    private val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    @Volatile private var isRunning = false
    val running: Boolean get() = isRunning
    @Volatile private var activeWifiNetwork: Network? = null
    @Volatile private var inFlightSocket: Socket? = null
    @Volatile private var failureCount = 0
    @Volatile private var lastLoggedRefusalGateway: String? = null
    @Volatile private var silentPeerBackoffUntilMs: Long = 0L
    @Volatile private var lastWifiEnableAttemptMs: Long = 0L
    @Volatile private var lastSwitchAttemptMs: Long = 0L
    @Volatile private var lastScanAttemptMs: Long = 0L
    @Volatile private var notifiedServerOffForNetwork: Network? = null

    private var callbackRegistered = false
    private var probeJob: Job? = null
    private val wakeChannel = Channel<Unit>(Channel.CONFLATED)

    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (!isRunning) return
            if (activeWifiNetwork != network) {
                activeWifiNetwork = network
                resetBackoff()
                silentPeerBackoffUntilMs = 0L
                notifiedServerOffForNetwork = null
                AppLog.i("PhoneHotspotClient: Wi-Fi network available ($network)")
            }
            wakeChannel.trySend(Unit)
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: android.net.LinkProperties) {
            if (!isRunning) return
            if (activeWifiNetwork == null || activeWifiNetwork == network) {
                activeWifiNetwork = network
                wakeChannel.trySend(Unit)
            }
        }

        override fun onLost(network: Network) {
            if (activeWifiNetwork == network) {
                activeWifiNetwork = findActiveWifiNetwork()
                lastLoggedRefusalGateway = null
                failureCount = 0
                notifiedServerOffForNetwork = null
                closeInFlightSocket()
                AppLog.i("PhoneHotspotClient: Wi-Fi network lost ($network)")
            }
        }
    }

    @Synchronized
    fun start() {
        if (isRunning) {
            wakeChannel.trySend(Unit)
            return
        }
        isRunning = true
        resetBackoff()
        activeWifiNetwork = findActiveWifiNetwork()
        registerCallbackLocked()
        AppLog.i("PhoneHotspotClient: Started (watching car Wi-Fi for Head Unit Server :${PhoneHotspotPolicy.HEAD_UNIT_SERVER_PORT})")
        probeJob = scope.launch(Dispatchers.IO + CoroutineName("PhoneHotspotClient")) {
            probeLoop()
        }
    }

    @Synchronized
    fun stop() {
        if (!isRunning && probeJob == null && !callbackRegistered) return
        isRunning = false
        probeJob?.cancel()
        probeJob = null
        unregisterCallbackLocked()
        closeInFlightSocket()
        activeWifiNetwork = null
        lastLoggedRefusalGateway = null
        failureCount = 0
        silentPeerBackoffUntilMs = 0L
        lastWifiEnableAttemptMs = 0L
        lastSwitchAttemptMs = 0L
        lastScanAttemptMs = 0L
        notifiedServerOffForNetwork = null
        AppLog.i("PhoneHotspotClient: Stopped")
    }

    /**
     * Wakes the probe loop immediately. Pass [resetCooldowns] = true only for explicit user
     * actions so automatic pokes (e.g. repeated car-hotspot join failures) respect rate limits.
     */
    fun pokeNow(reason: String, resetCooldowns: Boolean = false) {
        if (!isRunning) return
        AppLog.d("PhoneHotspotClient: pokeNow ($reason, resetCooldowns=$resetCooldowns)")
        if (resetCooldowns) {
            resetBackoff()
            silentPeerBackoffUntilMs = 0L
            lastWifiEnableAttemptMs = 0L
            lastSwitchAttemptMs = 0L
            lastScanAttemptMs = 0L
        }
        if (activeWifiNetwork == null) {
            activeWifiNetwork = findActiveWifiNetwork()
        }
        wakeChannel.trySend(Unit)
    }

    /** Back off after the Head Unit Server accepted TCP but sent no handshake bytes (wedged server). */
    fun notifySilentPeer() {
        silentPeerBackoffUntilMs = SystemClock.elapsedRealtime() + SILENT_PEER_BACKOFF_MS
    }

    private fun resetBackoff() {
        failureCount = 0
        lastLoggedRefusalGateway = null
    }

    private fun registerCallbackLocked() {
        if (callbackRegistered) return
        try {
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            cm.registerNetworkCallback(request, wifiCallback)
            callbackRegistered = true
        } catch (e: Exception) {
            AppLog.w("PhoneHotspotClient: failed to register Wi-Fi callback: ${e.message}")
        }
    }

    private fun unregisterCallbackLocked() {
        if (!callbackRegistered) return
        try {
            cm.unregisterNetworkCallback(wifiCallback)
        } catch (_: Exception) {
        }
        callbackRegistered = false
    }

    private fun closeInFlightSocket() {
        val sock = inFlightSocket
        inFlightSocket = null
        if (sock != null) {
            try { sock.close() } catch (_: Exception) {}
        }
    }

    @Suppress("DEPRECATION")
    private fun findActiveWifiNetwork(): Network? = try {
        cm.allNetworks.firstOrNull { net ->
            cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    } catch (_: Exception) {
        null
    }

    private fun resolveGatewayIp(network: Network): String? {
        try {
            val routes = cm.getLinkProperties(network)?.routes.orEmpty()
            val defaultRouteGw = routes.firstOrNull { route ->
                (route.isDefaultRoute || route.destination.prefixLength == 0) &&
                    route.gateway is Inet4Address &&
                    PhoneHotspotPolicy.isUsableGateway(route.gateway?.hostAddress)
            }?.gateway?.hostAddress
            if (defaultRouteGw != null) return defaultRouteGw
        } catch (_: Exception) {
        }
        return try {
            @Suppress("DEPRECATION")
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            val gwInt = wifiManager?.dhcpInfo?.gateway ?: 0
            PhoneHotspotPolicy.ipv4FromLittleEndianInt(gwInt)
        } catch (_: Exception) {
            null
        }
    }

    private fun ensureCarWifiEnabled(): Boolean {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return false
        if (wifi.isWifiEnabled || wifi.wifiState == WifiManager.WIFI_STATE_ENABLING) return true
        val now = SystemClock.elapsedRealtime()
        if (lastWifiEnableAttemptMs == 0L || now - lastWifiEnableAttemptMs >= WIFI_ENABLE_COOLDOWN_MS) {
            if (!isRunning || !canConnect()) return false
            lastWifiEnableAttemptMs = now
            @Suppress("DEPRECATION")
            val ok = try { wifi.setWifiEnabled(true) } catch (e: Exception) {
                AppLog.w("PhoneHotspotClient: could not switch car Wi-Fi on: ${e.message}")
                false
            }
            AppLog.i("PhoneHotspotClient: car Wi-Fi client is off — switching it on to look for phone hotspot (ok=$ok)")
        }
        return false
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun maybeSwitchToKnownHotspot(): Boolean {
        val known = com.andrerinas.openheadunit.App.provide(context).settings.knownPhoneHotspotSsids
        if (known.isEmpty()) return false
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return false
        @Suppress("DEPRECATION")
        val currentSsid = try { wifi.connectionInfo?.ssid } catch (_: Exception) { null }
        val normalizedKnown = known.mapNotNull(PhoneHotspotPolicy::normalizeSsid).toSet()
        val currentNormalized = PhoneHotspotPolicy.normalizeSsid(currentSsid)
        if (currentNormalized != null && currentNormalized in normalizedKnown) return false

        val saved = try {
            @Suppress("DEPRECATION")
            wifi.configuredNetworks.orEmpty().mapNotNull { c ->
                c.SSID?.let { PhoneHotspotPolicy.SavedWifiNetwork(it, c.networkId) }
            }
        } catch (e: Exception) {
            AppLog.w("PhoneHotspotClient: could not read saved Wi-Fi networks: ${e.message}")
            emptyList()
        }
        val scanned = try {
            @Suppress("DEPRECATION")
            wifi.scanResults.orEmpty().map { s ->
                PhoneHotspotPolicy.ScannedWifiNetwork(s.SSID ?: "", s.level)
            }
        } catch (e: Exception) {
            AppLog.w("PhoneHotspotClient: could not read Wi-Fi scan results: ${e.message}")
            emptyList()
        }
        val targetNetId = PhoneHotspotPolicy.preferredHotspotNetworkId(known, currentSsid, saved, scanned)
        val now = SystemClock.elapsedRealtime()
        if (targetNetId != null) {
            if (lastSwitchAttemptMs == 0L || now - lastSwitchAttemptMs >= SWITCH_COOLDOWN_MS) {
                if (!isRunning || !canConnect()) return false
                lastSwitchAttemptMs = now
                @Suppress("DEPRECATION")
                val ok = try { wifi.enableNetwork(targetNetId, true) } catch (e: Exception) {
                    AppLog.w("PhoneHotspotClient: could not switch to known phone hotspot: ${e.message}")
                    false
                }
                AppLog.i("PhoneHotspotClient: known Android Auto phone hotspot is in range — switching car Wi-Fi to it (netId=$targetNetId, ok=$ok)")
                return ok
            }
        } else if (lastScanAttemptMs == 0L || now - lastScanAttemptMs >= SCAN_COOLDOWN_MS) {
            if (!isRunning || !canConnect()) return false
            lastScanAttemptMs = now
            @Suppress("DEPRECATION")
            try { wifi.startScan() } catch (_: Exception) {}
            AppLog.d("PhoneHotspotClient: scanning for known phone hotspot")
        }
        return false
    }

    private suspend fun CoroutineScope.probeLoop() {
        while (this.isActive && isRunning) {
            if (!canConnect()) {
                waitForWake(IDLE_WAIT_MS)
                continue
            }
            val silentWaitMs = silentPeerBackoffUntilMs - SystemClock.elapsedRealtime()
            if (silentWaitMs > 0L) {
                waitForWake(silentWaitMs)
                continue
            }
            if (!ensureCarWifiEnabled()) {
                waitForWake(WIFI_ENABLE_WAIT_MS)
                continue
            }
            if (maybeSwitchToKnownHotspot()) {
                waitForWake(SWITCH_SETTLE_WAIT_MS)
                continue
            }
            val network = activeWifiNetwork ?: findActiveWifiNetwork()?.also { activeWifiNetwork = it }
            if (network == null) {
                waitForWake(IDLE_WAIT_MS)
                continue
            }
            val gatewayIp = resolveGatewayIp(network)
            if (!PhoneHotspotPolicy.isUsableGateway(gatewayIp)) {
                waitForWake(PhoneHotspotPolicy.backoffDelayMs(0))
                continue
            }
            if (lastLoggedRefusalGateway != null && lastLoggedRefusalGateway != gatewayIp) {
                resetBackoff()
            }

            val targetIp = gatewayIp!!
            val socket = Socket()
            inFlightSocket = socket
            if (!this.isActive || !isRunning) {
                if (inFlightSocket === socket) inFlightSocket = null
                try { socket.close() } catch (_: Exception) {}
                break
            }
            val connected = try {
                // Explicitly bind to wlan0 so traffic never leaves over the car's 4G T-Box.
                network.bindSocket(socket)
                socket.tcpNoDelay = true
                socket.connect(
                    InetSocketAddress(targetIp, PhoneHotspotPolicy.HEAD_UNIT_SERVER_PORT),
                    PhoneHotspotPolicy.CONNECT_TIMEOUT_MS
                )
                true
            } catch (e: IOException) {
                if (this.isActive && isRunning) {
                    if (lastLoggedRefusalGateway != targetIp) {
                        lastLoggedRefusalGateway = targetIp
                        AppLog.i(
                            "PhoneHotspotClient: $targetIp:${PhoneHotspotPolicy.HEAD_UNIT_SERVER_PORT} " +
                                "not reachable (${e.message}) — backing off"
                        )
                    } else {
                        AppLog.d(
                            "PhoneHotspotClient: $targetIp:${PhoneHotspotPolicy.HEAD_UNIT_SERVER_PORT} " +
                                "still not reachable (${e.message})"
                        )
                    }
                }
                false
            } catch (e: Exception) {
                if (this.isActive && isRunning) {
                    AppLog.w("PhoneHotspotClient: connect error for $targetIp: ${e.message}")
                }
                false
            }

            if (inFlightSocket === socket) inFlightSocket = null

            if (!connected) {
                try { socket.close() } catch (_: Exception) {}
                val delayMs = PhoneHotspotPolicy.backoffDelayMs(failureCount)
                failureCount++
                if (failureCount == 2 && notifiedServerOffForNetwork != network && this.isActive && isRunning && canConnect()) {
                    val known = com.andrerinas.openheadunit.App.provide(context).settings.knownPhoneHotspotSsids
                        .mapNotNull(PhoneHotspotPolicy::normalizeSsid)
                        .toSet()
                    if (known.isNotEmpty()) {
                        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                        @Suppress("DEPRECATION")
                        val currentSsid = try { wifi?.connectionInfo?.ssid } catch (_: Exception) { null }
                        val normalized = PhoneHotspotPolicy.normalizeSsid(currentSsid)
                        if (normalized != null && normalized in known) {
                            notifiedServerOffForNetwork = network
                            onServerNotRunning?.invoke()
                        }
                    }
                }
                waitForWake(delayMs)
                continue
            }

            // Anti-wedge guard: never leave an idle connected socket open to the Head Unit Server.
            if (!this.isActive || !isRunning || !canConnect()) {
                AppLog.i("PhoneHotspotClient: Connected to $targetIp but no longer allowed — closing socket immediately")
                try { socket.close() } catch (_: Exception) {}
                waitForWake(IDLE_WAIT_MS)
                continue
            }

            resetBackoff()
            AppLog.i("PhoneHotspotClient: Connected to $targetIp:${PhoneHotspotPolicy.HEAD_UNIT_SERVER_PORT}")
            onSocketConnected(socket)
            // Drain any stale conflated wake signal so we don't immediately open a duplicate TCP socket.
            while (wakeChannel.tryReceive().isSuccess) {}
            // Wait until woken (e.g. after disconnect or explicit poke) before probing again.
            waitForWake(POST_CONNECT_WAIT_MS)
        }
    }

    private suspend fun waitForWake(timeoutMs: Long) {
        withTimeoutOrNull(timeoutMs) {
            wakeChannel.receive()
        }
    }

    companion object {
        private const val IDLE_WAIT_MS = 5_000L
        private const val POST_CONNECT_WAIT_MS = 5_000L
        private const val SILENT_PEER_BACKOFF_MS = 30_000L
        private const val WIFI_ENABLE_COOLDOWN_MS = 15_000L
        private const val WIFI_ENABLE_WAIT_MS = 3_000L
        private const val SWITCH_COOLDOWN_MS = 20_000L
        private const val SCAN_COOLDOWN_MS = 20_000L
        private const val SWITCH_SETTLE_WAIT_MS = 3_000L
    }
}
