/*
 * Derived from shilapi/xcertplay & fatihdonmezdev/DiPlay-MG4 (GPL-3.0).
 * Adapted for MG4Play (AGPL-3.0) with native MG4 MFi 3.0 hardware & SAIC integration.
 */
package com.mg4play.carplay.protocol.transport

import com.mg4play.carplay.protocol.iap2.body.Iap2BodyReader
import com.mg4play.carplay.protocol.iap2.catalog.Iap2Endpoints
import com.mg4play.carplay.protocol.iap2.message.Iap2Messages
import com.mg4play.carplay.protocol.iap2.session.Iap2Session
import com.mg4play.carplay.protocol.iap2.wire.Iap2Frame
import com.mg4play.carplay.protocol.iap2.wire.Iap2Parameter
import com.mg4play.carplay.protocol.iap2.wire.Iap2WireCodec
import com.mg4play.carplay.protocol.transport.Iap2VehicleStatus.electricVehicleComponents
import java.io.IOException
import kotlin.math.min

/** The wireless transport identity advertised on the Bluetooth identification session. */
class Iap2WirelessIdentification(
    val bluetoothMac: String,
    val ssid: String,
) {
    private val macBytes: ByteArray

    init {
        require(MAC_ADDRESS.matches(bluetoothMac)) {
            "bluetoothMac must be six colon-separated hexadecimal bytes"
        }
        require(ssid.isNotBlank()) { "Wireless SSID must not be blank" }
        require('\u0000' !in ssid) { "Wireless SSID must not contain U+0000" }
        macBytes = ByteArray(6) { index ->
            bluetoothMac.substring(index * 3, index * 3 + 2).toInt(16).toByte()
        }
    }

    internal fun bluetoothMacBytes(): ByteArray = macBytes.copyOf()

    private companion object {
        private val MAC_ADDRESS = Regex("^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$")
    }
}

/** Required identity for the minimal wired or wireless iAP2 identification exchange. */
data class Iap2IdentificationConfig(
    val name: String,
    val modelIdentifier: String,
    val manufacturer: String,
    val serialNumber: String,
    val firmwareVersion: String,
    val hardwareVersion: String,
    /** The iPhone USB interface used by CarPlay, supplied explicitly by the deployment. */
    val carPlayUsbInterfaceNumber: Int,
    val language: String = "en",
    /** This app's own EA protocol identifier; it deliberately does not claim a CarPlay EA flag. */
    val externalAccessoryProtocol: String = "com.mg4play.carplay",
    /** Non-null selects the wireless Bluetooth and WirelessCarPlay transport components. */
    val wireless: Iap2WirelessIdentification? = null,
    /** Advertises and enables iAP2 LocationInformation from the accessory to the phone. */
    val locationInformationEnabled: Boolean = false,
    /** Declares an electric vehicle and answers the phone's vehicle-status subscription. */
    val vehicleStatusEnabled: Boolean = false,
    /** The charging inlets declared with [vehicleStatusEnabled]. */
    val chargingConnectors: EvChargingConnectors = EvChargingConnectors.CCS2_TYPE2,
    /** Also offer wheel speed ($PASCD) in the location component; needs [locationInformationEnabled]. */
    val vehicleSpeedEnabled: Boolean = false,
    /** Advertises RouteGuidanceDisplayComponent (0x001E) and route guidance updates (0x5200-0x5203). */
    val routeGuidanceEnabled: Boolean = true,
) {
    constructor(
        name: String,
        modelIdentifier: String,
        manufacturer: String,
        serialNumber: String,
        firmwareVersion: String,
        hardwareVersion: String,
        wireless: Iap2WirelessIdentification,
        language: String = "en",
        externalAccessoryProtocol: String = "com.mg4play.carplay",
    ) : this(
        name = name,
        modelIdentifier = modelIdentifier,
        manufacturer = manufacturer,
        serialNumber = serialNumber,
        firmwareVersion = firmwareVersion,
        hardwareVersion = hardwareVersion,
        carPlayUsbInterfaceNumber = 0,
        language = language,
        externalAccessoryProtocol = externalAccessoryProtocol,
        wireless = wireless,
    )

    init {
        listOf(name, modelIdentifier, manufacturer, serialNumber, firmwareVersion, hardwareVersion).forEach {
            require(it.isNotBlank()) { "Identification identity strings must not be blank" }
        }
        require(language.isNotBlank()) { "Identification language must not be blank" }
        require(externalAccessoryProtocol.isNotBlank()) { "External accessory protocol must not be blank" }
        listOf(
            name,
            modelIdentifier,
            manufacturer,
            serialNumber,
            firmwareVersion,
            hardwareVersion,
            language,
            externalAccessoryProtocol,
        ).forEach {
            require('\u0000' !in it) { "NUL-terminated identification strings must not contain U+0000" }
        }
        require(carPlayUsbInterfaceNumber in 0..0xff) {
            "carPlayUsbInterfaceNumber must be in 0..255"
        }
    }
}

private fun formatParameterIds(parameterIds: Set<Int>): String =
    parameterIds.sorted().joinToString(prefix = "[", postfix = "]") {
        "0x${it.toString(16).padStart(4, '0')}"
    }

/** Identification failures distinguished from the underlying iAP2 transport failure. */
sealed class Iap2IdentificationException(message: String) : IOException(message) {
    class Rejected(parameterIds: Set<Int>) : Iap2IdentificationException(
        "iAP2 identification rejected parameters ${formatParameterIds(parameterIds)}; " +
            "no removable optional components remained",
    ) {
        val parameterIds: Set<Int> = parameterIds.toSet()
    }

    class UnexpectedMessage(messageId: Int) : Iap2IdentificationException(
        "Unexpected iAP2 identification message 0x${messageId.toString(16).padStart(4, '0')}",
    )
}

/**
 * Synchronous accessory-side wired or wireless identification over an already owned CSM channel.
 *
 * This is intentionally only identification: it neither invokes MFi nor itself starts any
 * CarPlay, subscription, power, media, or UI service.
 */
class Iap2IdentificationClient(private val session: Iap2Session) {
    /** Waits for link negotiation, then completes the 1D00/1D01/1D02 exchange. */
    @Throws(Iap2TransportException::class, Iap2IdentificationException::class)
    fun identify(
        config: Iap2IdentificationConfig,
        timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
    ): Iap2IdentificationConfig {
        require(timeoutMillis in 1..MAXIMUM_TIMEOUT_MILLIS) {
            "timeoutMillis must be in 1..$MAXIMUM_TIMEOUT_MILLIS"
        }
        val deadlineNanos = System.nanoTime() + timeoutMillis * NANOS_PER_MILLISECOND
        if (!session.awaitReady(remainingMillis(deadlineNanos))) {
            throw Iap2TransportException.TimedOut("Timed out waiting for iAP2 control session readiness")
        }

        val exchange = newExchange(config)
        while (true) {
            val frame = session.recv(remainingMillis(deadlineNanos))
                ?: throw Iap2TransportException.TimedOut("Timed out waiting for iAP2 identification")
            val handled = exchange.handleFrame(frame) { remainingMillis(deadlineNanos) }
                ?: throw Iap2IdentificationException.UnexpectedMessage(frame.messageId)
            if (handled) return exchange.currentConfig
        }
    }

    /** Creates a stateful per-session identification exchange usable inside a unified iAP2 handshake loop. */
    internal fun newExchange(
        config: Iap2IdentificationConfig,
        onProgress: (String) -> Unit = {},
    ): Exchange = Exchange(config, onProgress)

    internal inner class Exchange(
        initialConfig: Iap2IdentificationConfig,
        private val onProgress: (String) -> Unit,
    ) {
        var currentConfig: Iap2IdentificationConfig = initialConfig
            private set
        private var sentIdentification = false
        private var accepted = false
        private var rejectionRetries = 0

        /**
         * Handles a single identification frame (`0x1D00`/`0x1D02`/`0x1D03`).
         *
         * Returns `true` when identification was accepted (`0x1D02`), `false` when `0x1D00` or a
         * recoverable `0x1D03` was answered with `0x1D01`, or `null` when [frame] is not an
         * identification message.
         */
        @Throws(Iap2TransportException::class, Iap2IdentificationException::class)
        fun handleFrame(
            frame: Iap2Frame,
            remainingMillis: () -> Long,
        ): Boolean? = when (frame.messageId) {
            START_IDENTIFICATION -> {
                sendCurrentIdentification(remainingMillis)
                sentIdentification = true
                onProgress("iap2 rx=0x1d00 tx=0x1d01 identification-information")
                false
            }
            IDENTIFICATION_ACCEPTED -> {
                accepted = true
                true
            }
            IDENTIFICATION_REJECTED -> {
                val params = Iap2BodyReader.of(frame).list()
                val rejected = params.mapTo(LinkedHashSet()) { it.id }
                val reduced = if (sentIdentification && !accepted && rejectionRetries < MAX_REJECTION_RETRIES) {
                    stripRejectedOptionalComponents(currentConfig, params)
                } else {
                    null
                }
                if (reduced != null) {
                    rejectionRetries++
                    currentConfig = reduced
                    onProgress(
                        "iap2 rx=0x1d03 rejected=${formatParameterIds(rejected)}; " +
                            "retrying 0x1d01 without optional components " +
                            "(ev=${reduced.vehicleStatusEnabled} " +
                            "loc=${reduced.locationInformationEnabled} " +
                            "rg=${reduced.routeGuidanceEnabled})",
                    )
                    sendCurrentIdentification(remainingMillis)
                    false
                } else {
                    throw Iap2IdentificationException.Rejected(rejected)
                }
            }
            else -> null
        }

        private fun sendCurrentIdentification(remainingMillis: () -> Long) {
            val budget = remainingMillis()
            if (budget <= 0L) throw Iap2TransportException.TimedOut("iAP2 identification timed out")
            session.send(identificationInformation(currentConfig), budget)
        }
    }

    companion object {
        const val START_IDENTIFICATION = 0x1d00
        const val IDENTIFICATION_INFORMATION = 0x1d01
        const val IDENTIFICATION_ACCEPTED = 0x1d02
        const val IDENTIFICATION_REJECTED = 0x1d03

        private const val DEFAULT_TIMEOUT_MILLIS = 10_000L
        private const val MAXIMUM_TIMEOUT_MILLIS = 5 * 60 * 1_000L
        private const val NANOS_PER_MILLISECOND = 1_000_000L
        private const val MAX_REJECTION_RETRIES = 3

        private const val PARAM_MESSAGES_SENT_BY_ACCESSORY = 6
        private const val PARAM_MESSAGES_RECEIVED_FROM_DEVICE = 7
        private const val PARAM_VEHICLE_INFORMATION_COMPONENT = 20
        private const val PARAM_VEHICLE_STATUS_COMPONENT = 21
        private const val PARAM_LOCATION_INFORMATION_COMPONENT = 22
        private const val PARAM_ROUTE_GUIDANCE_DISPLAY_COMPONENT = 30

        /**
         * Strips optional identification components explicitly rejected in `0x1D03`
         * (`IdentificationRejected`) so the accessory can retry `0x1D01` once per rejected
         * optional feature (matching Apple's iAP2 spec and stock MG4 `libiap2.so`).
         *
         * Returns `null` if [rejectedParams] is empty, contains any mandatory/transport parameter
         * (such as `0x0010` USBHostTransport, `0x0011` BluetoothTransport, or `0x0018`
         * WirelessCarPlayTransport), or cannot be cleanly resolved by disabling optional components.
         */
        internal fun stripRejectedOptionalComponents(
            current: Iap2IdentificationConfig,
            rejectedParams: List<Iap2Parameter>,
        ): Iap2IdentificationConfig? {
            if (rejectedParams.isEmpty()) return null
            var next = current
            for (param in rejectedParams) {
                when (param.id) {
                    PARAM_VEHICLE_INFORMATION_COMPONENT,
                    PARAM_VEHICLE_STATUS_COMPONENT,
                    -> {
                        if (!current.vehicleStatusEnabled) return null
                        next = next.copy(vehicleStatusEnabled = false)
                    }
                    PARAM_LOCATION_INFORMATION_COMPONENT -> {
                        if (!current.locationInformationEnabled) return null
                        next = next.copy(locationInformationEnabled = false, vehicleSpeedEnabled = false)
                    }
                    PARAM_ROUTE_GUIDANCE_DISPLAY_COMPONENT -> {
                        if (!current.routeGuidanceEnabled) return null
                        next = next.copy(routeGuidanceEnabled = false)
                    }
                    PARAM_MESSAGES_SENT_BY_ACCESSORY -> {
                        // In iAP2, 0x1D03 marks rejected params as void (0-byte payload). When
                        // 0x0006/0x0007 is void alongside an optional component (20/21/22/30),
                        // stripping that component also removes its message IDs from 6/7. If
                        // 6/7 is void alone, `next == current` at the end still returns null.
                        if (param.payload.isEmpty()) continue
                        if (param.payload.size % 2 != 0) return null
                        for (msgId in Iap2WireCodec.readU16List(param.payload)) {
                            next = when (msgId) {
                                Iap2VehicleStatus.VEHICLE_STATUS_UPDATE -> {
                                    if (!current.vehicleStatusEnabled) return null
                                    next.copy(vehicleStatusEnabled = false)
                                }
                                LOCATION_INFORMATION -> {
                                    if (!current.locationInformationEnabled) return null
                                    next.copy(locationInformationEnabled = false, vehicleSpeedEnabled = false)
                                }
                                START_ROUTE_GUIDANCE_UPDATES,
                                STOP_ROUTE_GUIDANCE_UPDATES,
                                -> {
                                    if (!current.routeGuidanceEnabled) return null
                                    next.copy(routeGuidanceEnabled = false)
                                }
                                else -> return null
                            }
                        }
                    }
                    PARAM_MESSAGES_RECEIVED_FROM_DEVICE -> {
                        if (param.payload.isEmpty()) continue
                        if (param.payload.size % 2 != 0) return null
                        for (msgId in Iap2WireCodec.readU16List(param.payload)) {
                            next = when (msgId) {
                                Iap2VehicleStatus.START_VEHICLE_STATUS_UPDATES,
                                Iap2VehicleStatus.STOP_VEHICLE_STATUS_UPDATES,
                                -> {
                                    if (!current.vehicleStatusEnabled) return null
                                    next.copy(vehicleStatusEnabled = false)
                                }
                                START_LOCATION_INFORMATION,
                                STOP_LOCATION_INFORMATION,
                                -> {
                                    if (!current.locationInformationEnabled) return null
                                    next.copy(locationInformationEnabled = false, vehicleSpeedEnabled = false)
                                }
                                ROUTE_GUIDANCE_UPDATE,
                                ROUTE_GUIDANCE_MANEUVER_UPDATE,
                                -> {
                                    if (!current.routeGuidanceEnabled) return null
                                    next.copy(routeGuidanceEnabled = false)
                                }
                                else -> return null
                            }
                        }
                    }
                    else -> return null
                }
            }
            return next.takeIf { it != current }
        }

        /** Builds the smallest honest LIVI-compatible wired or wireless IdentificationInformation. */
        fun identificationInformation(config: Iap2IdentificationConfig): Iap2Frame {
            val wireless = config.wireless
            var sentMessages = if (config.routeGuidanceEnabled) {
                MESSAGES_SENT_BY_ACCESSORY
            } else {
                MESSAGES_SENT_BY_ACCESSORY.filterNot {
                    it == START_ROUTE_GUIDANCE_UPDATES || it == STOP_ROUTE_GUIDANCE_UPDATES
                }.toIntArray()
            }
            var receivedMessages = if (config.routeGuidanceEnabled) {
                MESSAGES_RECEIVED_FROM_PHONE
            } else {
                MESSAGES_RECEIVED_FROM_PHONE.filterNot {
                    it == ROUTE_GUIDANCE_UPDATE || it == ROUTE_GUIDANCE_MANEUVER_UPDATE
                }.toIntArray()
            }
            if (config.locationInformationEnabled) {
                sentMessages += LOCATION_INFORMATION
                receivedMessages += intArrayOf(START_LOCATION_INFORMATION, STOP_LOCATION_INFORMATION)
            }
            if (config.vehicleStatusEnabled) {
                sentMessages += Iap2VehicleStatus.VEHICLE_STATUS_UPDATE
                receivedMessages += intArrayOf(
                    Iap2VehicleStatus.START_VEHICLE_STATUS_UPDATES,
                    Iap2VehicleStatus.STOP_VEHICLE_STATUS_UPDATES,
                )
            }
            return Iap2Messages.build(Iap2Endpoints.IDENTIFICATION_INFORMATION) {
                string(0, config.name)
                string(1, config.modelIdentifier)
                string(2, config.manufacturer)
                string(3, config.serialNumber)
                string(4, config.firmwareVersion)
                string(5, config.hardwareVersion)
                u16List(
                    6,
                    if (wireless == null) {
                        sentMessages.asIterable()
                    } else {
                        sentMessages.filterNot { it == POWER_SOURCE_UPDATE }.toIntArray().asIterable() +
                            ACCESSORY_WIFI_CONFIGURATION_INFORMATION
                    },
                )
                u16List(
                    7,
                    if (wireless == null) {
                        receivedMessages.asIterable()
                    } else {
                        receivedMessages.asIterable() + WIRELESS_PHONE_MESSAGES.asIterable()
                    },
                )
                u8(8, if (wireless == null) 2 else 0)
                u16(9, 20)
                group(10) {
                    u8(0, 1)
                    string(1, config.externalAccessoryProtocol)
                    u8(2, 0)
                }
                string(12, config.language)
                strings(13, listOf(config.language))
                if (wireless == null) {
                    group(16) {
                        u16(0, 0)
                        string(1, "USBHostTransport")
                        void(2)
                        u8(3, config.carPlayUsbInterfaceNumber)
                        void(4)
                    }
                } else {
                    group(17) {
                        u16(0, 0)
                        string(1, "blue")
                        void(2)
                        bytes(3, wireless.bluetoothMacBytes())
                        string(4, "blue")
                        void(5)
                    }
                    group(24) {
                        u16(0, 1)
                        string(1, wireless.ssid)
                        void(2)
                        u16(3, 1)
                        void(4)
                        void(5)
                    }
                }
                if (config.vehicleStatusEnabled) electricVehicleComponents(config.manufacturer, config.chargingConnectors)
                if (config.locationInformationEnabled) {
                    group(22) {
                        u16(0, 0)
                        string(1, config.name)
                        void(17)
                        void(18)
                        if (config.vehicleSpeedEnabled) void(20)
                    }
                }
                if (config.routeGuidanceEnabled) {
                    group(30) {
                        u16(0, 42)
                        string(1, "RouteGuidance")
                        // Without these limits the iPhone may omit road names from 0x5201/0x5202.
                        u16(2, 64) // MaxCurrentRoadNameLength
                        u16(4, 64) // MaxAfterManeuverRoadNameLength
                        u16(6, 8)
                    }
                }
            }
        }

        private fun remainingMillis(deadlineNanos: Long): Long {
            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0) throw Iap2TransportException.TimedOut("iAP2 identification timed out")
            return min(MAXIMUM_TIMEOUT_MILLIS, (remainingNanos + NANOS_PER_MILLISECOND - 1) / NANOS_PER_MILLISECOND)
        }

        private const val START_ROUTE_GUIDANCE_UPDATES = 0x5200
        private const val ROUTE_GUIDANCE_UPDATE = 0x5201
        private const val ROUTE_GUIDANCE_MANEUVER_UPDATE = 0x5202
        private const val STOP_ROUTE_GUIDANCE_UPDATES = 0x5203

        /* Include the authentication messages implemented by Iap2MfiAuthenticationClient. */
        private val MESSAGES_SENT_BY_ACCESSORY = intArrayOf(
            0xaa01, // AuthenticationCertificate
            0xaa03, // AuthenticationResponse
            0x5000, // StartNowPlayingUpdates
            0x5002, // StopNowPlayingUpdates
            START_ROUTE_GUIDANCE_UPDATES, // StartRouteGuidanceUpdates
            STOP_ROUTE_GUIDANCE_UPDATES, // StopRouteGuidanceUpdates
            0xae00, // StartPowerUpdates
            0xae02, // StopPowerUpdates
            0x4157, // StartCommunicationsUpdates
            0x4159, // StopCommunicationsUpdates
            0x4154, // StartCallStateUpdates
            0x4156, // StopCallStateUpdates
            0xae03, // PowerSourceUpdate
            0x4301, // CarPlayStartSession
        )
        private val MESSAGES_RECEIVED_FROM_PHONE = intArrayOf(
            0xaa00, // RequestAuthenticationCertificate
            0xaa02, // RequestAuthenticationChallengeResponse
            0xaa04, // AuthenticationFailed
            0xaa05, // AuthenticationSucceeded
            0xea00, // StartExternalAccessoryProtocolSession
            0xea01, // StopExternalAccessoryProtocolSession
            0x5001, // NowPlayingUpdate
            ROUTE_GUIDANCE_UPDATE, // RouteGuidanceUpdate
            ROUTE_GUIDANCE_MANEUVER_UPDATE, // RouteGuidanceManeuverUpdate
            0xae01, // PowerUpdate
            0x4158, // CommunicationsUpdate
            0x4155, // CallStateUpdate
            0x4300, // CarPlayAvailability
        )
        private const val POWER_SOURCE_UPDATE = 0xae03
        private const val ACCESSORY_WIFI_CONFIGURATION_INFORMATION = 0x5703
        private const val LOCATION_INFORMATION = 0xfffb
        private const val START_LOCATION_INFORMATION = 0xfffa
        private const val STOP_LOCATION_INFORMATION = 0xfffc
        private val WIRELESS_PHONE_MESSAGES = intArrayOf(0x4e0d, 0x4e0e, 0x5702)
    }
}
