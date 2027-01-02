/*
 * Derived from shilapi/xcertplay & fatihdonmezdev/DiPlay-MG4 (GPL-3.0).
 * Adapted for MG4Play (AGPL-3.0) with native MG4 MFi 3.0 hardware & SAIC integration.
 */
package com.mg4play.carplay.protocol.network

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import com.mg4play.carplay.protocol.airplay.AirPlayConfig
import com.mg4play.carplay.protocol.airplay.AirPlayIdentity
import java.io.BufferedReader
import java.io.Closeable
import java.io.IOException
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceInfo
import javax.jmdns.ServiceListener

data class CarPlayBonjourEndpoint(
    val serviceName: String,
    val host: String,
    val port: Int,
    val bluetoothId: String?,
)

sealed interface CarPlayBonjourEvent {
    data class Discovery(val stage: Stage, val ipv4Count: Int = 0, val ipv6Count: Int = 0) : CarPlayBonjourEvent {
        enum class Stage { ADDED, NO_MATCHING_ADDRESS, INVALID_PORT }
    }
    data class Resolved(val endpoint: CarPlayBonjourEndpoint) : CarPlayBonjourEvent

    data class Probed(
        val endpoint: CarPlayBonjourEndpoint,
        val attempts: Int,
        val statusLine: String?,
        val error: IOException?,
    ) : CarPlayBonjourEvent
}

/** Saved reports need discovery outcomes without phone names, addresses, or pairing identifiers. */
fun CarPlayBonjourEvent.diagnosticSummary(): String = when (this) {
    is CarPlayBonjourEvent.Discovery -> "control discovery stage=$stage ipv4=$ipv4Count ipv6=$ipv6Count"
    is CarPlayBonjourEvent.Resolved ->
        "control resolved family=${if (':' in endpoint.host) "IPv6" else "IPv4"} port=${endpoint.port}"
    is CarPlayBonjourEvent.Probed -> {
        val status = statusLine?.let { Regex("^HTTP/\\d(?:\\.\\d)? (\\d{3})(?: |$)").find(it)?.groupValues?.get(1) }
        "control probe attempts=$attempts status=${status ?: "none"} error=${error?.javaClass?.simpleName ?: "none"}"
    }
}

/** Pure protocol values shared by the Android runtime and JVM tests. */
object CarPlayBonjourProtocol {
    fun airPlayTxtRecords(
        config: AirPlayConfig,
        identity: AirPlayIdentity,
    ): Map<String, String> = linkedMapOf(
        "deviceid" to config.deviceId,
        "features" to "0x44540380,0x61",
        "flags" to "0x4",
        "model" to config.model,
        "srcvers" to config.sourceVersion,
        "protovers" to "1.1",
        "pi" to identity.pairingId,
        "pk" to identity.publicKeyHex,
    )

    /**
     * Converts a 48-bit (or up to 64-bit) colon-delimited hex device ID to Apple's unsigned 64-bit
     * base-10 decimal (`%llu`) required by `CarPlayControlClient` for `AirPlay-Receiver-Device-ID`.
     */
    fun receiverDeviceIdDecimal(deviceId: String): String {
        require('\r' !in deviceId && '\n' !in deviceId) {
            "deviceId must not contain a line break"
        }
        val hex = deviceId.trim().replace(":", "")
        require(hex.isNotEmpty() && hex.length <= 16 && hex.all(::isHexDigit)) {
            "deviceId must contain a 1..16 digit hexadecimal value"
        }
        return hex.toULong(16).toString()
    }

    /**
     * Builds the JmDNS local hostname. Including [ifaceName] prevents RFC 6762 hostname collisions
     * when `ap0` and `usb0` run JmDNS simultaneously.
     */
    fun mdnsHostName(deviceId: String, ifaceName: String? = null): String {
        val sanitizedDeviceId = deviceId.replace(":", "").filter { it.isLetterOrDigit() }
        val sanitizedIface = ifaceName
            ?.trim()
            ?.lowercase(Locale.ROOT)
            ?.replace(Regex("[^a-z0-9-]"), "")
            ?.takeIf { it.isNotEmpty() }
        return if (sanitizedIface != null) {
            "carplay-$sanitizedDeviceId-$sanitizedIface"
        } else {
            "carplay-$sanitizedDeviceId"
        }
    }

    fun connectProbeRequest(
        host: String,
        port: Int,
        sourceVersion: String,
        deviceId: String,
    ): String {
        val unbracketedHost = host.removeSurrounding("[", "]").substringBefore('%')
        require(unbracketedHost.isNotBlank()) { "host must not be blank" }
        require(port in 1..65535) { "port must be in 1..65535" }
        require(sourceVersion.isNotEmpty()) { "sourceVersion must not be empty" }
        require('\r' !in sourceVersion && '\n' !in sourceVersion) {
            "sourceVersion must not contain a line break"
        }
        require('\r' !in unbracketedHost && '\n' !in unbracketedHost) {
            "host must not contain a line break"
        }
        val receiverDeviceId = receiverDeviceIdDecimal(deviceId)
        val hostHeader = if (':' in unbracketedHost) {
            "[$unbracketedHost]:$port"
        } else {
            "$unbracketedHost:$port"
        }
        return "GET /ctrl-int/1/connect HTTP/1.1\r\n" +
            "Host: $hostHeader\r\n" +
            "User-Agent: AirPlay/$sourceVersion\r\n" +
            "AirPlay-Receiver-Device-ID: $receiverDeviceId\r\n" +
            "Connection: close\r\n" +
            "\r\n"
    }

    /**
     * Filters `_carplay-ctrl._tcp` addresses against the bound local interface's address family,
     * IPv4 subnet (when known), and IPv6 link-local scope so JmDNS wildcard `[::]:5353` multicast
     * leakage across interfaces (`usb0` <-> `wlan0`/`ap0`) is discarded.
     */
    internal fun selectMatchingAddress(
        candidates: Iterable<InetAddress>,
        localAddress: InetAddress?,
        localPrefixLength: Int? = null,
        localIfaceName: String? = null,
    ): InetAddress? {
        val usable = candidates.filterNot {
            it.isAnyLocalAddress || it.isLoopbackAddress || it.isMulticastAddress
        }
        if (localAddress == null) {
            return usable.firstOrNull { it is Inet6Address && it.isLinkLocalAddress }
                ?: usable.firstOrNull { it is Inet4Address }
                ?: usable.firstOrNull { it is Inet6Address }
                ?: usable.firstOrNull()
        }
        val normalizedLocalIface = localIfaceName?.trim()?.takeIf { it.isNotEmpty() }
        return when (localAddress) {
            is Inet4Address -> usable
                .filterIsInstance<Inet4Address>()
                .firstOrNull { candidate ->
                    !candidate.address.contentEquals(localAddress.address) &&
                        (localPrefixLength == null || localPrefixLength !in 1..32 ||
                            sameIpv4Subnet(localAddress, candidate, localPrefixLength))
                }

            is Inet6Address -> {
                val localScopeId = localAddress.scopeId
                val effectiveIface = normalizedLocalIface ?: localAddress.scopedInterface?.name
                val matched = usable
                    .filterIsInstance<Inet6Address>()
                    .firstOrNull { candidate ->
                        if (candidate.address.contentEquals(localAddress.address)) return@firstOrNull false
                        if (localAddress.isLinkLocalAddress && !candidate.isLinkLocalAddress) return@firstOrNull false
                        val candidateIface = candidate.scopedInterface?.name
                        if (candidateIface != null && effectiveIface != null && candidateIface != effectiveIface) {
                            return@firstOrNull false
                        }
                        if (candidate.scopeId != 0 && localScopeId != 0 && candidate.scopeId != localScopeId) {
                            return@firstOrNull false
                        }
                        true
                    } ?: return null
                applyScopeIfNeeded(matched, localAddress)
            }

            else -> null
        }
    }

    internal fun sameIpv4Subnet(a: Inet4Address, b: Inet4Address, prefixLength: Int): Boolean {
        if (prefixLength <= 0) return true
        val mask = if (prefixLength >= 32) -1 else (-1 shl (32 - prefixLength))
        return (ipv4ToInt(a.address) and mask) == (ipv4ToInt(b.address) and mask)
    }

    internal fun isHttpSuccessStatus(statusLine: String?): Boolean {
        if (statusLine == null) return false
        val code = HTTP_STATUS_REGEX.find(statusLine)?.groupValues?.get(1)?.toIntOrNull()
        return code != null && code in 200..299
    }

    private fun applyScopeIfNeeded(candidate: Inet6Address, localAddress: Inet6Address): Inet6Address {
        if (candidate.scopeId != 0 || candidate.scopedInterface != null) return candidate
        val scopedIface = localAddress.scopedInterface
        if (scopedIface != null) {
            return runCatching { Inet6Address.getByAddress(null, candidate.address, scopedIface) }
                .getOrDefault(candidate)
        }
        val scope = localAddress.scopeId
        if (scope == 0) return candidate
        return runCatching { Inet6Address.getByAddress(null, candidate.address, scope) }
            .getOrDefault(candidate)
    }

    private fun ipv4ToInt(bytes: ByteArray): Int =
        ((bytes[0].toInt() and 0xff) shl 24) or
            ((bytes[1].toInt() and 0xff) shl 16) or
            ((bytes[2].toInt() and 0xff) shl 8) or
            (bytes[3].toInt() and 0xff)

    private fun isHexDigit(c: Char): Boolean =
        c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

    private val HTTP_STATUS_REGEX = Regex("^HTTP/\\d(?:\\.\\d)? (\\d{3})(?: |$)")
}

/** Tracks probed `(name, host, port)` endpoints with failure eviction and teardown reset. */
internal class SeenBonjourServices {
    data class Key(
        val name: String,
        val host: String,
        val port: Int,
    )

    private val keys = ConcurrentHashMap.newKeySet<Key>()

    fun tryClaim(name: String, host: String, port: Int): Key? {
        val key = Key(name, host, port)
        return if (keys.add(key)) key else null
    }

    fun release(key: Key) {
        keys.remove(key)
    }

    fun removeByName(name: String) {
        keys.removeIf { it.name == name }
    }

    fun clear() {
        keys.clear()
    }

    fun contains(name: String, host: String, port: Int): Boolean =
        keys.contains(Key(name, host, port))
}

/**
 * Publishes the accessory AirPlay service and discovers the iPhone's CarPlay control service.
 *
 * The NSD callbacks only enqueue work. Resolution, probing, and [onEvent] all run on the worker
 * started by [start], so a blocking consumer callback never runs on the caller or main thread.
 */
class CarPlayBonjour(
    context: Context,
    private val config: AirPlayConfig,
    private val identity: AirPlayIdentity,
    private val advertisedHost: String? = null,
    private val useInterfaceMdns: Boolean = false,
    private val controlProbeDelayMillis: Long = DEFAULT_CONTROL_PROBE_DELAY_MS,
    private val ifaceName: String? = null,
    private val onEvent: (CarPlayBonjourEvent) -> Unit = {},
) : Closeable {
    private data class QueuedInterfaceService(
        val key: SeenBonjourServices.Key,
        val endpoint: CarPlayBonjourEndpoint,
        val address: InetAddress,
    )

    init {
        require(controlProbeDelayMillis >= 0L) { "controlProbeDelayMillis must be >= 0" }
    }
    private val nsdManager = (context.applicationContext ?: context)
        .getSystemService(Context.NSD_SERVICE) as NsdManager
    private val services = LinkedBlockingQueue<Pair<String, NsdServiceInfo>>()
    private val interfaceServices = LinkedBlockingQueue<QueuedInterfaceService>()
    private val discoveryEvents = LinkedBlockingQueue<CarPlayBonjourEvent.Discovery>(32)
    private val seenServices = SeenBonjourServices()
    private val pendingNsdResolutions = ConcurrentHashMap.newKeySet<String>()
    private val lifecycleLock = Any()
    private val localAdvertisedAddress = advertisedHostAddress()
    private val boundInterfaceName = resolveEffectiveInterfaceName(localAdvertisedAddress)
    private val boundIpv4PrefixLength = resolveLocalIpv4PrefixLength(localAdvertisedAddress)
    private val multicastLock = runCatching {
        (context.applicationContext ?: context)
            .getSystemService(WifiManager::class.java)
            ?.createMulticastLock("mg4play-bonjour")
            ?.apply { setReferenceCounted(false) }
    }.getOrNull()

    private var started = false
    @Volatile
    private var closed = false
    private var registrationRequested = false
    private var discoveryRequested = false
    @Volatile
    private var registeredAtNs = 0L
    @Volatile
    private var worker: Thread? = null
    @Volatile
    private var activeSocket: Socket? = null
    private var interfaceMdns: JmDNS? = null

    /**
     * Clears remembered `_carplay-ctrl._tcp` endpoints so subsequent resolutions (e.g. after
     * session teardown or an explicit reconnect request) will re-probe even if the phone kept the
     * same service name, IP, and port.
     */
    fun clearSeenServices() {
        seenServices.clear()
    }

    private val interfaceListener = object : ServiceListener {
        override fun serviceAdded(event: ServiceEvent) {
            if (!closed) {
                discoveryEvents.offer(CarPlayBonjourEvent.Discovery(CarPlayBonjourEvent.Discovery.Stage.ADDED))
                event.dns.requestServiceInfo(event.type, event.name, true)
            }
        }

        override fun serviceRemoved(event: ServiceEvent) {
            seenServices.removeByName(event.name)
        }

        override fun serviceResolved(event: ServiceEvent) {
            if (closed) return
            val info = event.info
            val address = CarPlayBonjourProtocol.selectMatchingAddress(
                candidates = info.inetAddresses.asIterable(),
                localAddress = localAdvertisedAddress,
                localPrefixLength = boundIpv4PrefixLength,
                localIfaceName = boundInterfaceName,
            )
            if (address == null || info.port !in 1..65535) {
                discoveryEvents.offer(CarPlayBonjourEvent.Discovery(
                    if (address == null) CarPlayBonjourEvent.Discovery.Stage.NO_MATCHING_ADDRESS
                    else CarPlayBonjourEvent.Discovery.Stage.INVALID_PORT,
                    info.inetAddresses.count { it is Inet4Address }, info.inetAddresses.count { it is Inet6Address },
                ))
                return
            }
            val host = address.hostAddress ?: return
            val key = seenServices.tryClaim(event.name, host, info.port) ?: return
            val endpoint = CarPlayBonjourEndpoint(
                event.name, host, info.port,
                info.getPropertyString("id"),
            )
            if (!interfaceServices.offer(QueuedInterfaceService(key, endpoint, address))) {
                seenServices.release(key)
            }
        }
    }

    private val registrationListener = object : NsdManager.RegistrationListener {
        override fun onServiceRegistered(serviceInfo: NsdServiceInfo) = Unit

        override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
            Log.w(TAG, "AirPlay NSD registration failed code=$errorCode")
        }

        override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) = Unit

        override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
            Log.w(TAG, "AirPlay NSD unregistration failed code=$errorCode")
        }
    }

    private val discoveryListener = object : NsdManager.DiscoveryListener {
        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.w(TAG, "CarPlay control discovery failed code=$errorCode")
        }

        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.w(TAG, "CarPlay control discovery stop failed code=$errorCode")
        }

        override fun onDiscoveryStarted(serviceType: String) = Unit

        override fun onDiscoveryStopped(serviceType: String) = Unit

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            if (closed) return
            val name = serviceInfo.serviceName ?: return
            val type = serviceInfo.serviceType ?: CARPLAY_CONTROL_SERVICE_TYPE
            val nsdKey = "$type|$name"
            if (!pendingNsdResolutions.add(nsdKey)) return
            if (!services.offer(nsdKey to serviceInfo)) {
                pendingNsdResolutions.remove(nsdKey)
            }
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            val name = serviceInfo.serviceName ?: return
            val type = serviceInfo.serviceType ?: CARPLAY_CONTROL_SERVICE_TYPE
            pendingNsdResolutions.remove("$type|$name")
            seenServices.removeByName(name)
        }
    }

    /** Starts publication and discovery. Calling this more than once is harmless. */
    fun start() {
        synchronized(lifecycleLock) {
            check(!closed) { "CarPlayBonjour is closed" }
            if (started) return
            started = true
            try {
                runCatching { multicastLock?.acquire() }
                if (useInterfaceMdns) {
                    val address = requireNotNull(localAdvertisedAddress) {
                        "Interface mDNS requires a local advertised address"
                    }
                    val hostName = CarPlayBonjourProtocol.mdnsHostName(config.deviceId, boundInterfaceName)
                    val dns = JmDNS.create(address, hostName)
                    interfaceMdns = dns
                    dns.addServiceListener("$CARPLAY_CONTROL_SERVICE_TYPE.local.", interfaceListener)
                    dns.registerService(ServiceInfo.create(
                        "$AIRPLAY_SERVICE_TYPE.local.", config.deviceName, config.port,
                        0, 0, CarPlayBonjourProtocol.airPlayTxtRecords(config, identity),
                    ))
                    registeredAtNs = System.nanoTime()
                } else {
                    registerAirPlay()
                    registeredAtNs = System.nanoTime()
                    registrationRequested = true
                    nsdManager.discoverServices(
                        CARPLAY_CONTROL_SERVICE_TYPE,
                        NsdManager.PROTOCOL_DNS_SD,
                        discoveryListener,
                    )
                    discoveryRequested = true
                }
                worker = Thread(::runWorker, WORKER_NAME).apply {
                    isDaemon = true
                    start()
                }
            } catch (error: Exception) {
                closed = true
                if (registrationRequested) {
                    registrationRequested = false
                    runCatching { nsdManager.unregisterService(registrationListener) }
                }
                if (discoveryRequested) {
                    discoveryRequested = false
                    runCatching { nsdManager.stopServiceDiscovery(discoveryListener) }
                }
                worker?.interrupt()
                worker = null
                runCatching { interfaceMdns?.close() }
                interfaceMdns = null
                runCatching { if (multicastLock?.isHeld == true) multicastLock.release() }
                throw error
            }
        }
    }

    override fun close() {
        val workerToJoin: Thread?
        val dnsToClose: JmDNS?
        synchronized(lifecycleLock) {
            if (closed) return
            closed = true
            if (registrationRequested) {
                registrationRequested = false
                runCatching { nsdManager.unregisterService(registrationListener) }
            }
            if (discoveryRequested) {
                discoveryRequested = false
                runCatching { nsdManager.stopServiceDiscovery(discoveryListener) }
            }
            activeSocket?.let { socket -> runCatching { socket.close() } }
            activeSocket = null
            services.clear()
            interfaceServices.clear()
            discoveryEvents.clear()
            seenServices.clear()
            pendingNsdResolutions.clear()
            dnsToClose = interfaceMdns
            interfaceMdns = null
            workerToJoin = worker
            worker = null
            workerToJoin?.interrupt()
            runCatching { if (multicastLock?.isHeld == true) multicastLock.release() }
        }
        runCatching { dnsToClose?.close() }
        workerToJoin?.let(::joinWorker)
    }

    @Suppress("DEPRECATION")
    private fun registerAirPlay() {
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = config.deviceName
            serviceType = AIRPLAY_SERVICE_TYPE
            port = config.port
            CarPlayBonjourProtocol.airPlayTxtRecords(config, identity).forEach { (key, value) ->
                setAttribute(key, value)
            }
            localAdvertisedAddress?.let(::setHost)
        }
        nsdManager.registerService(
            serviceInfo,
            NsdManager.PROTOCOL_DNS_SD,
            registrationListener,
        )
    }

    private fun advertisedHostAddress(): InetAddress? {
        val value = advertisedHost?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val address = try {
            InetAddress.getByName(value.removeSurrounding("[", "]"))
        } catch (error: Exception) {
            throw IllegalArgumentException("Invalid advertised host: $value", error)
        }
        require(!address.isLoopbackAddress) {
            "advertisedHost must not be a loopback address"
        }
        require(address !is Inet6Address || address.isLinkLocalAddress) {
            "advertisedHost must be link-local IPv6 or IPv4"
        }
        return address
    }

    private fun resolveEffectiveInterfaceName(address: InetAddress?): String? {
        ifaceName?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        advertisedHost
            ?.substringAfter('%', "")
            ?.removeSuffix("]")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { return it }
        (address as? Inet6Address)?.scopedInterface?.name?.takeIf { it.isNotBlank() }?.let { return it }
        if (address != null) {
            runCatching { NetworkInterface.getByInetAddress(address)?.name }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?.let { return it }
        }
        return null
    }

    private fun resolveLocalIpv4PrefixLength(address: InetAddress?): Int? {
        val v4 = address as? Inet4Address ?: return null
        return runCatching {
            val nif = NetworkInterface.getByInetAddress(v4)
                ?: boundInterfaceName?.let { NetworkInterface.getByName(it) }
                ?: return@runCatching null
            nif.interfaceAddresses
                .firstOrNull { it.address is Inet4Address && it.address.address.contentEquals(v4.address) }
                ?.networkPrefixLength
                ?.toInt()
                ?.takeIf { it in 1..32 }
        }.getOrNull()
    }

    private fun runWorker() {
        while (!closed) {
            if (useInterfaceMdns) {
                try {
                    while (true) emit(discoveryEvents.poll() ?: break)
                    val queued = interfaceServices.poll(
                        WORKER_POLL_MILLIS, TimeUnit.MILLISECONDS,
                    ) ?: continue
                    emit(CarPlayBonjourEvent.Resolved(queued.endpoint))
                    val probed = probe(queued.endpoint, queued.address)
                    if (probed == null || !isProbeSuccess(probed)) {
                        seenServices.release(queued.key)
                    }
                    probed?.let(::emit)
                } catch (_: InterruptedException) {
                    return
                } catch (error: Exception) {
                    if (!closed) Log.w(TAG, "Interface CarPlay service handling failed", error)
                }
                continue
            }
            val queuedNsd = try {
                services.poll(WORKER_POLL_MILLIS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                return
            } ?: continue
            if (closed) return
            try {
                handleService(queuedNsd.first, queuedNsd.second)
            } catch (_: InterruptedException) {
                return
            } catch (error: Exception) {
                if (!closed) Log.w(TAG, "CarPlay control service handling failed", error)
            }
        }
    }

    private fun handleService(nsdKey: String, service: NsdServiceInfo) {
        val resolved = try {
            resolveWithRetry(service)
        } finally {
            pendingNsdResolutions.remove(nsdKey)
        } ?: return
        val address = preferredAddress(resolved) ?: return
        val port = resolved.port
        if (port !in 1..65535) return
        val serviceName = resolved.serviceName ?: service.serviceName ?: return
        val host = address.hostAddress ?: return
        val key = seenServices.tryClaim(serviceName, host, port) ?: return
        val bluetoothId = resolved.attributes
            ?.get("id")
            ?.let(::decodeTxtValue)
            ?.takeIf { it.isNotBlank() }
        val endpoint = CarPlayBonjourEndpoint(
            serviceName = serviceName,
            host = host,
            port = port,
            bluetoothId = bluetoothId,
        )
        emit(CarPlayBonjourEvent.Resolved(endpoint))
        val probed = probe(endpoint, address)
        if (probed == null || !isProbeSuccess(probed)) {
            seenServices.release(key)
        }
        probed?.let(::emit)
    }

    private fun isProbeSuccess(probed: CarPlayBonjourEvent.Probed): Boolean =
        probed.error == null && CarPlayBonjourProtocol.isHttpSuccessStatus(probed.statusLine)

    @Suppress("DEPRECATION")
    private fun resolveWithRetry(service: NsdServiceInfo): NsdServiceInfo? {
        repeat(RESOLVE_ATTEMPTS) { attempt ->
            if (closed) return null
            val latch = CountDownLatch(1)
            val resolved = AtomicReference<NsdServiceInfo?>()
            val failure = AtomicInteger(FAILURE_NONE)
            val listener = object : NsdManager.ResolveListener {
                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    resolved.set(serviceInfo)
                    latch.countDown()
                }

                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    failure.set(errorCode)
                    latch.countDown()
                }
            }
            val submitted = try {
                synchronized(lifecycleLock) {
                    if (closed) {
                        false
                    } else {
                        nsdManager.resolveService(service, listener)
                        true
                    }
                }
            } catch (error: RuntimeException) {
                Log.w(TAG, "CarPlay control service resolution failed", error)
                false
            }
            if (!submitted) return null
            val completed = try {
                latch.await(RESOLVE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
            } catch (error: InterruptedException) {
                throw error
            }
            if (!completed) {
                Log.w(TAG, "CarPlay control service resolution timed out")
                return null
            }
            resolved.get()?.let { return it }
            if (failure.get() != NsdManager.FAILURE_ALREADY_ACTIVE) {
                Log.w(TAG, "CarPlay control service resolution failed code=${failure.get()}")
                return null
            }
            if (!closed && attempt + 1 < RESOLVE_ATTEMPTS) {
                Thread.sleep(RESOLVE_RETRY_DELAY_MILLIS)
            }
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun preferredAddress(serviceInfo: NsdServiceInfo): InetAddress? {
        val addresses = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            serviceInfo.hostAddresses.orEmpty()
        } else {
            listOfNotNull(serviceInfo.host)
        }
        return CarPlayBonjourProtocol.selectMatchingAddress(
            candidates = addresses,
            localAddress = localAdvertisedAddress,
            localPrefixLength = boundIpv4PrefixLength,
            localIfaceName = boundInterfaceName,
        )
    }

    private fun probe(
        endpoint: CarPlayBonjourEndpoint,
        address: InetAddress,
    ): CarPlayBonjourEvent.Probed? {
        awaitControlProbeDelay()
        var lastError: IOException? = null
        repeat(MAX_PROBE_ATTEMPTS) { attempt ->
            if (closed) return null
            try {
                val statusLine = probeOnce(address, endpoint.port)
                return CarPlayBonjourEvent.Probed(
                    endpoint = endpoint,
                    attempts = attempt + 1,
                    statusLine = statusLine,
                    error = null,
                )
            } catch (error: IOException) {
                lastError = error
            } catch (error: RuntimeException) {
                lastError = IOException("AirPlay control probe failed", error)
            }
            if (closed) return null
            if (attempt + 1 < MAX_PROBE_ATTEMPTS) {
                Thread.sleep(PROBE_RETRY_DELAY_MILLIS)
            }
        }
        return CarPlayBonjourEvent.Probed(
            endpoint = endpoint,
            attempts = MAX_PROBE_ATTEMPTS,
            statusLine = null,
            error = lastError,
        )
    }

    private fun probeOnce(address: InetAddress, port: Int): String {
        val socket = Socket()
        synchronized(lifecycleLock) {
            check(!closed) { "CarPlayBonjour is closed" }
            activeSocket = socket
        }
        try {
            localAdvertisedAddress?.let { socket.bind(InetSocketAddress(it, 0)) }
            socket.connect(InetSocketAddress(address, port), CONNECT_TIMEOUT_MILLIS)
            socket.soTimeout = READ_TIMEOUT_MILLIS
            val host = address.hostAddress
                ?: throw IOException("AirPlay control service has no host address")
            val request = CarPlayBonjourProtocol.connectProbeRequest(
                host = host,
                port = port,
                sourceVersion = config.sourceVersion,
                deviceId = config.deviceId,
            )
            val output = socket.getOutputStream()
            output.write(request.toByteArray(StandardCharsets.US_ASCII))
            output.flush()
            val reader = BufferedReader(
                InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII),
            )
            return reader.readLine()
                ?: throw IOException("AirPlay control probe returned no status line")
        } finally {
            synchronized(lifecycleLock) {
                if (activeSocket === socket) activeSocket = null
            }
            runCatching { socket.close() }
        }
    }

    private fun emit(event: CarPlayBonjourEvent) {
        if (closed) return
        try {
            onEvent(event)
        } catch (error: RuntimeException) {
            Log.w(TAG, "CarPlay Bonjour event callback failed", error)
        }
    }

    private fun awaitControlProbeDelay() {
        val registeredNs = registeredAtNs
        if (controlProbeDelayMillis <= 0L || registeredNs == 0L) return
        while (!closed) {
            val remainingMs = remainingControlProbeDelayMillis(
                registeredAtNs = registeredNs,
                nowNs = System.nanoTime(),
                delayMillis = controlProbeDelayMillis,
            )
            if (remainingMs <= 0L) return
            Thread.sleep(minOf(remainingMs, CONTROL_PROBE_DELAY_SLICE_MILLIS))
        }
    }

    private fun decodeTxtValue(value: ByteArray): String =
        String(value, StandardCharsets.UTF_8).trimEnd('\u0000')

    private fun joinWorker(worker: Thread) {
        if (worker === Thread.currentThread()) return
        try {
            worker.join(JOIN_TIMEOUT_MILLIS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    internal companion object {
        const val TAG = "MG4PlayBonjour"
        const val WORKER_NAME = "carplay-bonjour"
        const val AIRPLAY_SERVICE_TYPE = "_airplay._tcp"
        const val CARPLAY_CONTROL_SERVICE_TYPE = "_carplay-ctrl._tcp"
        const val DEFAULT_CONTROL_PROBE_DELAY_MS = 1_000L
        private const val CONTROL_PROBE_DELAY_SLICE_MILLIS = 100L
        const val WORKER_POLL_MILLIS = 500L
        const val RESOLVE_ATTEMPTS = 3
        const val RESOLVE_TIMEOUT_MILLIS = 10_000L
        const val RESOLVE_RETRY_DELAY_MILLIS = 250L
        const val MAX_PROBE_ATTEMPTS = 7
        const val PROBE_RETRY_DELAY_MILLIS = 1_500L
        const val CONNECT_TIMEOUT_MILLIS = 3_000
        const val READ_TIMEOUT_MILLIS = 3_000
        const val JOIN_TIMEOUT_MILLIS = 2_000L
        const val FAILURE_NONE = -1

        internal fun remainingControlProbeDelayMillis(
            registeredAtNs: Long,
            nowNs: Long,
            delayMillis: Long,
        ): Long {
            if (delayMillis <= 0L || registeredAtNs == 0L) return 0L
            val targetNs = registeredAtNs + TimeUnit.MILLISECONDS.toNanos(delayMillis)
            val remainingNs = targetNs - nowNs
            if (remainingNs <= 0L) return 0L
            return (remainingNs + 999_999L) / 1_000_000L
        }
    }
}
