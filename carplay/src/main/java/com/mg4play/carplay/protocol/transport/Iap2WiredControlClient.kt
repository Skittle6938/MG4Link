/*
 * Derived from shilapi/xcertplay & fatihdonmezdev/DiPlay-MG4 (GPL-3.0).
 * Adapted for MG4Play (AGPL-3.0) with native MG4 MFi 3.0 hardware & SAIC integration.
 */
package com.mg4play.carplay.protocol.transport

import com.mg4play.carplay.protocol.iap2.message.Iap2CarPlayMessages
import com.mg4play.carplay.protocol.iap2.message.Iap2ControlMessages
import com.mg4play.carplay.protocol.iap2.session.Iap2Session
import com.mg4play.carplay.protocol.iap2.wire.Iap2Frame
import java.net.Inet6Address
import java.net.InetAddress
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The wired LIVI control sequence after a CSM channel is ready:
 * Identification, MFi, power announcement, five update subscriptions, then CarPlay availability.
 *
 * The caller retains ownership of [session]. While [run] is active it is the only receiver and
 * forwards each non-availability CSM frame to [onIncoming]; it neither opens NCM nor implements
 * an AirPlay receiver.
 */
class Iap2WiredControlClient(
    private val session: Iap2Session,
    private val mfi: Iap2MfiAuthenticationClient,
) {
    private val usb0ReadySignaled = AtomicBoolean(false)

    @Volatile
    private var carPlayStartPending = false

    /** True while a `0x4300` was received before `usb0` IPv6 became ready and `0x4301` is pending. */
    val isCarPlayStartPending: Boolean get() = carPlayStartPending

    /**
     * Reactive trigger invoked when wired `usb0` IPv6 becomes available after `0x4300` was already
     * received with a `null` endpoint. The active [run] loop will re-query `endpointProvider` and
     * emit `0x4301` without waiting for the iPhone to send another `0x4300`.
     */
    fun notifyUsb0Ready() {
        usb0ReadySignaled.set(true)
    }

    fun run(
        identification: Iap2IdentificationConfig,
        endpoint: Iap2WiredCarPlayEndpoint,
        availableCurrentMilliAmps: Int,
        timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
        locationProvider: Iap2LocationProvider? = null,
        vehicleStatusProvider: VehicleStatusProvider? = null,
        onIncoming: (Iap2Frame) -> Unit = {},
        onProgress: (String) -> Unit = {},
    ): Iap2WiredControlResult = run(
        identification = identification,
        endpointProvider = { endpoint },
        availableCurrentMilliAmps = availableCurrentMilliAmps,
        timeoutMillis = timeoutMillis,
        locationProvider = locationProvider,
        vehicleStatusProvider = vehicleStatusProvider,
        onIncoming = onIncoming,
        onProgress = onProgress,
    )

    fun run(
        identification: Iap2IdentificationConfig,
        endpointProvider: () -> Iap2WiredCarPlayEndpoint?,
        availableCurrentMilliAmps: Int,
        timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
        locationProvider: Iap2LocationProvider? = null,
        vehicleStatusProvider: VehicleStatusProvider? = null,
        onIncoming: (Iap2Frame) -> Unit = {},
        onProgress: (String) -> Unit = {},
    ): Iap2WiredControlResult {
        require(availableCurrentMilliAmps in 0..0xffff) {
            "availableCurrentMilliAmps must be in 0..65535"
        }
        require(timeoutMillis == NO_TIMEOUT_MILLIS || timeoutMillis in 1..MAX_TIMEOUT_MILLIS) {
            "timeoutMillis must be in 1..$MAX_TIMEOUT_MILLIS or NO_TIMEOUT_MILLIS"
        }

        val deadlineNanos = Iap2ControlDeadline(timeoutMillis)
        carPlayStartPending = false
        usb0ReadySignaled.set(false)
        val identified = identification.withVehicleStatusFrom(vehicleStatusProvider)
        if (identified.vehicleStatusEnabled != identification.vehicleStatusEnabled) {
            onProgress("iap2 no battery reading: not declaring an electric vehicle")
        }
        var stage = Iap2WiredControlStage.IDENTIFIED
        val handshake = Iap2Handshake.perform(
            session = session,
            identification = identified,
            mfi = mfi,
            remainingMillis = { remainingMillis(deadlineNanos) },
            onProgress = onProgress,
            onIdentified = {
                if (stage.ordinal < Iap2WiredControlStage.IDENTIFIED.ordinal) {
                    stage = Iap2WiredControlStage.IDENTIFIED
                }
            },
            onAuthenticated = {
                if (stage.ordinal < Iap2WiredControlStage.AUTHENTICATED.ordinal) {
                    stage = Iap2WiredControlStage.AUTHENTICATED
                }
            },
        )
        stage = Iap2WiredControlStage.AUTHENTICATED
        deadlineNanos.authenticated()

        val acceptedId = handshake.acceptedIdentification
        send(powerSourceUpdate(availableCurrentMilliAmps), deadlineNanos)
        for (subscription in subscriptions(includeRouteGuidance = acceptedId.routeGuidanceEnabled)) {
            send(subscription, deadlineNanos)
        }
        stage = Iap2WiredControlStage.SUBSCRIBED
        onProgress("iap2 power/subscriptions sent")

        var forwardedFrames = 0
        var carPlayStartSessions = 0
        val pendingFrames = ArrayDeque(handshake.deferredFrames)
        val location = Iap2LocationReporter(
            if (acceptedId.locationInformationEnabled) locationProvider else null,
            onProgress,
        )
        val vehicleStatus = Iap2VehicleStatusReporter(
            if (acceptedId.vehicleStatusEnabled) vehicleStatusProvider else null,
            onProgress,
        )
        try {
            while (true) {
                if (carPlayStartPending && usb0ReadySignaled.getAndSet(false)) {
                    val resolved = endpointProvider()
                    if (session.isClosed) {
                        return Iap2WiredControlResult(
                            Iap2WiredControlTerminal.CHANNEL_CLOSED,
                            stage,
                            forwardedFrames,
                            carPlayStartSessions,
                        )
                    }
                    if (resolved != null) {
                        carPlayStartPending = false
                        send(carPlayStartSession(resolved), deadlineNanos)
                        stage = Iap2WiredControlStage.CARPLAY_START_SENT
                        carPlayStartSessions++
                        onProgress("iap2 tx=0x4301 carplay-start-session (deferred usb0 ready)")
                    } else {
                        onProgress("iap2 deferred 0x4301 still waiting: wired usb0 endpoint not ready")
                    }
                }

                val remaining = remainingMillis(deadlineNanos)
                if (remaining == 0L) {
                    return Iap2WiredControlResult(Iap2WiredControlTerminal.TIMED_OUT, stage, forwardedFrames, carPlayStartSessions)
                }
                location.tick { send(it, deadlineNanos) }
                vehicleStatus.tick { send(it, deadlineNanos) }
                val basePollTimeout = vehicleStatus.pollTimeout(location.pollTimeout(remaining))
                val pollTimeout = if (carPlayStartPending) {
                    minOf(basePollTimeout, PENDING_USB0_POLL_MILLIS)
                } else {
                    basePollTimeout
                }
                val incoming = pendingFrames.pollFirst() ?: session.recv(pollTimeout)
                if (incoming == null) {
                    if (session.isClosed) {
                        return Iap2WiredControlResult(
                            Iap2WiredControlTerminal.CHANNEL_CLOSED,
                            stage,
                            forwardedFrames,
                            carPlayStartSessions,
                        )
                    }
                    if (remainingMillis(deadlineNanos) == 0L) {
                        return Iap2WiredControlResult(
                            Iap2WiredControlTerminal.TIMED_OUT,
                            stage,
                            forwardedFrames,
                            carPlayStartSessions,
                        )
                    }
                    continue
                }

                when (incoming.messageId) {
                    CARPLAY_AVAILABILITY -> {
                        onProgress("iap2 rx=0x4300 carplay-availability")
                        onProgress(carPlayAvailabilitySummary(incoming.payload))
                        // Clear any pre-existing usb0 signal before querying; if usb0 comes up
                        // during or after endpointProvider(), notifyUsb0Ready() re-arms the retry.
                        usb0ReadySignaled.set(false)
                        // LIVI sends its wired answer on every availability notification; do not gate it on
                        // the phone's advertised availability boolean.
                        val resolved = endpointProvider()
                        if (session.isClosed) {
                            return Iap2WiredControlResult(
                                Iap2WiredControlTerminal.CHANNEL_CLOSED,
                                stage,
                                forwardedFrames,
                                carPlayStartSessions,
                            )
                        }
                        if (resolved != null) {
                            carPlayStartPending = false
                            send(carPlayStartSession(resolved), deadlineNanos)
                            stage = Iap2WiredControlStage.CARPLAY_START_SENT
                            carPlayStartSessions++
                            onProgress("iap2 tx=0x4301 carplay-start-session")
                        } else {
                            carPlayStartPending = true
                            onProgress("iap2 0x4301 skipped: wired usb0 endpoint not ready")
                        }
                    }

                    Iap2LocationMessages.START_LOCATION_INFORMATION, Iap2LocationMessages.STOP_LOCATION_INFORMATION -> {
                        location.handle(incoming) { send(it, deadlineNanos) }
                    }

                    Iap2VehicleStatus.START_VEHICLE_STATUS_UPDATES, Iap2VehicleStatus.STOP_VEHICLE_STATUS_UPDATES -> {
                        vehicleStatus.handle(incoming) { send(it, deadlineNanos) }
                    }

                    else -> {
                        onProgress("iap2 rx=0x${incoming.messageId.toString(16).padStart(4, '0')}")
                        onIncoming(incoming)
                        forwardedFrames++
                    }
                }
            }
        } finally {
            carPlayStartPending = false
            locationProvider?.stop()
        }
    }

    private fun send(frame: Iap2Frame, deadlineNanos: Iap2ControlDeadline) {
        session.send(frame, requireRemaining(deadlineNanos))
    }

    companion object {
        const val NO_TIMEOUT_MILLIS = Long.MAX_VALUE

        /** Recommended wait budget for `usb0` NCM carrier + IPv6 link-local bring-up on `0x4300`. */
        const val DEFAULT_USB0_WAIT_MS = 12_000L

        private const val CARPLAY_AVAILABILITY = 0x4300
        private const val DEFAULT_TIMEOUT_MILLIS = 60_000L
        private const val MAX_TIMEOUT_MILLIS = 24 * 60 * 60 * 1_000L
        private const val PENDING_USB0_POLL_MILLIS = 200L

        /** Exact LIVI wired PowerSourceUpdate encoding: current and the charge-if-powered flag. */
        fun powerSourceUpdate(availableCurrentMilliAmps: Int): Iap2Frame =
            Iap2ControlMessages.powerSourceUpdate(availableCurrentMilliAmps, charging = true)

        /** Exact update subscription requests emitted by LIVI's wired bring-up. */
        fun subscriptions(includeRouteGuidance: Boolean = true): List<Iap2Frame> =
            Iap2ControlMessages.subscriptions(includeRouteGuidance)

        /** Builds the wired-only CarPlayStartSession message; no NCM or AirPlay socket is opened. */
        fun carPlayStartSession(endpoint: Iap2WiredCarPlayEndpoint): Iap2Frame =
            Iap2CarPlayMessages.startSession(
                wiredIpv6Addresses = endpoint.ipv6Addresses,
                airPlayPort = endpoint.airPlayPort,
                deviceIdentifier = endpoint.deviceIdentifier,
                publicKey = endpoint.publicKey,
                sourceVersion = endpoint.sourceVersion,
            )

        fun carPlayAvailabilitySummary(payload: ByteArray): String {
            return try {
                val availability = Iap2CarPlayMessages.availability(payload).wired
                val available = availability?.available
                val transport = availability?.identifier
                "iap2 4300 wiredAvailable=$available usbTransport=${transport ?: "none"}"
            } catch (error: Exception) {
                "iap2 4300 decode failed: ${error.message}"
            }
        }

        private fun requireRemaining(deadlineNanos: Iap2ControlDeadline): Long = remainingMillis(deadlineNanos).also {
            if (it == 0L) throw Iap2TransportException.TimedOut("Timed out during wired iAP2 control bring-up")
        }

        private fun remainingMillis(deadlineNanos: Iap2ControlDeadline): Long = deadlineNanos.remainingMillis()

    }
}

/** A configured wired AirPlay endpoint; configuration does not claim that either service is live. */
class Iap2WiredCarPlayEndpoint(
    ipv6Addresses: List<String>,
    val airPlayPort: Int,
    val publicKey: String,
    val sourceVersion: String,
    val deviceIdentifier: String? = null,
) {
    /** A stable copy so a caller cannot mutate a validated endpoint before it is encoded. */
    val ipv6Addresses: List<String> = ipv6Addresses.toList()

    init {
        require(ipv6Addresses.isNotEmpty()) { "At least one wired IPv6 address is required" }
        require(ipv6Addresses.all(::isIpv6Literal)) { "Every wired address must be an IPv6 text literal" }
        require(airPlayPort in 1..65535) { "airPlayPort must be in 1..65535" }
        require(publicKey.isNotEmpty()) { "publicKey is required and must not be empty" }
        require(sourceVersion.isNotEmpty()) { "sourceVersion is required and must not be empty" }
        require('\u0000' !in publicKey) { "publicKey must not contain U+0000" }
        require('\u0000' !in sourceVersion) { "sourceVersion must not contain U+0000" }
        deviceIdentifier?.let {
            require(it.isNotEmpty()) { "deviceIdentifier is optional, but must not be empty when provided" }
            require('\u0000' !in it) { "deviceIdentifier must not contain U+0000" }
        }
    }

    private companion object {
        fun isIpv6Literal(value: String): Boolean {
            if (value.contains('%') || '\u0000' in value || !value.contains(':')) return false
            return try {
                InetAddress.getByName(value) is Inet6Address
            } catch (_: Exception) {
                false
            }
        }
    }
}

enum class Iap2WiredControlStage {
    IDENTIFIED,
    AUTHENTICATED,
    SUBSCRIBED,
    CARPLAY_START_SENT,
}

enum class Iap2WiredControlTerminal { CHANNEL_CLOSED, TIMED_OUT }

/** End state of the control loop only; it is not evidence of NCM or AirPlay availability. */
data class Iap2WiredControlResult(
    val terminal: Iap2WiredControlTerminal,
    val stage: Iap2WiredControlStage,
    val forwardedFrames: Int,
    val carPlayStartSessionsSent: Int,
)
