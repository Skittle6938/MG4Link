package com.mg4play.carplay.protocol

import com.mg4play.carplay.mfi.MfiAuthenticator
import com.mg4play.carplay.protocol.airplay.AirPlayConfig
import com.mg4play.carplay.protocol.airplay.AirPlayCrypto
import com.mg4play.carplay.protocol.airplay.AirPlayDisplayConfig
import com.mg4play.carplay.protocol.airplay.AirPlayIdentity
import com.mg4play.carplay.protocol.airplay.AirPlayInfoPlist
import com.mg4play.carplay.protocol.airplay.BplistCodec
import com.mg4play.carplay.protocol.airplay.ControlCipher
import com.mg4play.carplay.protocol.airplay.MfiSapAuthSetup
import com.mg4play.carplay.protocol.airplay.PairingStore
import com.mg4play.carplay.protocol.airplay.RtspMessage
import com.mg4play.carplay.protocol.airplay.ScreenCodec
import com.mg4play.carplay.protocol.airplay.asciiBytes
import com.mg4play.carplay.protocol.iap2.body.Iap2BodyReader
import com.mg4play.carplay.protocol.iap2.message.Iap2AuthenticationMessages
import com.mg4play.carplay.protocol.iap2.message.Iap2Messages
import com.mg4play.carplay.protocol.iap2.session.Iap2Session
import com.mg4play.carplay.protocol.iap2.wire.Iap2CsmFramer
import com.mg4play.carplay.protocol.network.CarPlayBonjour
import com.mg4play.carplay.protocol.network.CarPlayBonjourProtocol
import com.mg4play.carplay.protocol.transport.BlockingDuplexByteStream
import com.mg4play.carplay.protocol.transport.EvChargingConnectors
import com.mg4play.carplay.protocol.transport.Iap2IdentificationClient
import com.mg4play.carplay.protocol.transport.Iap2IdentificationConfig
import com.mg4play.carplay.protocol.transport.Iap2MfiAuthenticationClient
import com.mg4play.carplay.protocol.transport.Iap2VehicleStatus
import com.mg4play.carplay.protocol.transport.Iap2WiredCarPlayEndpoint
import com.mg4play.carplay.protocol.transport.Iap2WiredControlClient
import com.mg4play.carplay.protocol.transport.Iap2WiredControlTerminal
import com.mg4play.carplay.protocol.transport.Iap2WirelessCarPlayEndpoint
import com.mg4play.carplay.protocol.transport.Iap2WirelessControlClient
import com.mg4play.carplay.protocol.transport.Iap2WirelessIdentification
import com.mg4play.carplay.protocol.transport.Iap2WirelessSecurity
import com.mg4play.carplay.protocol.transport.VehicleStatusSnapshot
import java.io.ByteArrayOutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class CarPlayProtocolCoreTest {

    @Test
    fun mfiSapAuthSetup_mfi30UsesSha256AndEncryptsRawSignatureWithAesCtr() {
        val fakeCert = byteArrayOf(0x30, 0x82.toByte(), 0x02, 0x5c, 0x11, 0x22, 0x33)
        val fakeSig = ByteArray(64) { (it + 1).toByte() }
        var signedDigest: ByteArray? = null
        val mfi = object : MfiAuthenticator {
            override fun protocolMajor(): Int = 3
            override fun readCertificate(maximumOutputLength: Int): ByteArray = fakeCert
            override fun signChallenge(challenge: ByteArray): ByteArray {
                signedDigest = challenge.copyOf()
                return fakeSig
            }
            override fun deviceId(): Long = 0x00000300L
            override fun readCertificateSerialNumber(): ByteArray = byteArrayOf(1, 2, 3)
        }

        val peerKeyPair = AirPlayCrypto.x25519Generate()
        val request = byteArrayOf(0x01) + peerKeyPair.publicKey
        val response = MfiSapAuthSetup.handle(request, mfi)
        assertNotNull(response)
        response!!

        val accessoryPub = response.copyOfRange(0, 32)
        val certLen = readU32Be(response, 32)
        assertEquals(fakeCert.size, certLen)
        val certBytes = response.copyOfRange(36, 36 + certLen)
        assertArrayEquals(fakeCert, certBytes)

        val sigLenOffset = 36 + certLen
        val sigLen = readU32Be(response, sigLenOffset)
        assertEquals(fakeSig.size, sigLen)
        val encryptedSig = response.copyOfRange(sigLenOffset + 4, sigLenOffset + 4 + sigLen)

        // Verify SHA-256(accessoryPub || peerPub) was passed to the MFi 3.0 chip.
        val expectedDigest = MessageDigest.getInstance("SHA-256").apply {
            update(accessoryPub)
            update(peerKeyPair.publicKey)
        }.digest()
        assertArrayEquals(expectedDigest, signedDigest)

        // Decrypt signature with peer-derived shared secret and verify exact match.
        val shared = AirPlayCrypto.x25519Shared(peerKeyPair.privateKey, accessoryPub)
        val aesKey = MessageDigest.getInstance("SHA-1").apply {
            update("AES-KEY".asciiBytes())
            update(shared)
        }.digest().copyOf(16)
        val aesIv = MessageDigest.getInstance("SHA-1").apply {
            update("AES-IV".asciiBytes())
            update(shared)
        }.digest().copyOf(16)
        val cipher = Cipher.getInstance("AES/CTR/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(aesIv))
        }
        assertArrayEquals(fakeSig, cipher.doFinal(encryptedSig))
    }

    @Test
    fun mfiSapAuthSetup_rejectsMalformedRequest() {
        val mfi = object : MfiAuthenticator {
            override fun protocolMajor(): Int = 3
            override fun readCertificate(maximumOutputLength: Int): ByteArray = ByteArray(4)
            override fun signChallenge(challenge: ByteArray): ByteArray = ByteArray(64)
            override fun deviceId(): Long = 0x300L
            override fun readCertificateSerialNumber(): ByteArray = ByteArray(4)
        }
        assertNull(MfiSapAuthSetup.handle(ByteArray(10), mfi))
        assertNull(MfiSapAuthSetup.handle(byteArrayOf(0x02) + ByteArray(32), mfi))
        assertNull(MfiSapAuthSetup.handle(byteArrayOf(0x01) + ByteArray(32), mfi)) // all-zero X25519 pubkey
    }

    @Test
    fun controlCipher_and_bplist_and_rtsp_roundTrip() {
        val keyA = ByteArray(32) { (it * 3 + 7).toByte() }
        val keyB = ByteArray(32) { (it * 5 + 11).toByte() }
        val sender = ControlCipher(readKey = keyB, writeKey = keyA)
        val receiver = ControlCipher(readKey = keyA, writeKey = keyB)

        val dict = linkedMapOf<String, Any?>(
            "model" to "MG4Play",
            "port" to 7001L,
            "flag" to true,
            "bytes" to byteArrayOf(0x0A, 0x0B, 0x0C),
        )
        val body = BplistCodec.encode(dict)
        val wireRequest = (
            "POST /info RTSP/1.0\r\n" +
                "CSeq: 1\r\n" +
                "Content-Length: ${body.size}\r\n\r\n"
            ).toByteArray(Charsets.US_ASCII) + body

        val sealed = sender.encrypt(wireRequest)
        val opened = receiver.decrypt(sealed)
        assertEquals(0, opened.rest.size)
        val parsed = RtspMessage.parseMessages(opened.data)
        assertEquals(1, parsed.messages.size)
        val decoded = BplistCodec.decode(parsed.messages[0].body) as Map<*, *>
        assertEquals("MG4Play", decoded["model"])
        assertEquals(7001L, decoded["port"])
        assertEquals(true, decoded["flag"])
    }

    @Test
    fun airPlayConfig_defaultsToPort7001_and_buildsValidInfoAndBonjour() {
        val identity = AirPlayIdentity.generate()
        val config = AirPlayConfig(
            deviceName = "MG4Play",
            deviceId = "AA:BB:CC:DD:EE:FF",
            btMac = "11:22:33:44:55:66",
            main = AirPlayDisplayConfig(widthPixels = 1280, heightPixels = 720, fps = 60),
        )
        assertEquals(7001, config.port)
        val info = AirPlayInfoPlist.build(config)
        assertEquals("MG4Play", info["model"])
        assertEquals("MG", info["manufacturer"])
        assertNotNull(info["displays"])
        assertNotNull(info["hidDevices"])

        val txt = CarPlayBonjourProtocol.airPlayTxtRecords(config, identity)
        assertEquals("AA:BB:CC:DD:EE:FF", txt["deviceid"])
        assertEquals(identity.pairingId, txt["pi"])
        assertEquals(identity.publicKeyHex, txt["pk"])

        val probe = CarPlayBonjourProtocol.connectProbeRequest("fe80::1%ap0", 7001, config.sourceVersion, config.deviceId)
        assertTrue(probe.contains("Host: [fe80::1]:7001"))
        // 0xAABBCCDDEEFF == 187723572702975 (Apple %llu unsigned 64-bit decimal format).
        assertTrue(probe.contains("AirPlay-Receiver-Device-ID: 187723572702975"))
        assertTrue(!probe.contains("AirPlay-Receiver-Device-ID: AABBCCDDEEFF"))
    }

    @Test
    fun connectProbeRequest_formatsReceiverDeviceIdAsUnsignedDecimalAndRejectsInvalidHex() {
        // Real MG4 head unit MAC from firmware/field logs: C4:BB:4C:34:D5:DB -> 216308716459483.
        val probe = CarPlayBonjourProtocol.connectProbeRequest(
            host = "fe80::a8bb:ccff:fedd:eeff%usb0",
            port = 54495,
            sourceVersion = AirPlayConfig.DEFAULT_SOURCE_VERSION,
            deviceId = "C4:BB:4C:34:D5:DB",
        )
        assertTrue(probe.contains("Host: [fe80::a8bb:ccff:fedd:eeff]:54495\r\n"))
        assertTrue(probe.contains("AirPlay-Receiver-Device-ID: 216308716459483\r\n"))

        // Full 64-bit unsigned boundary (2^64 - 1).
        assertEquals(
            "18446744073709551615",
            CarPlayBonjourProtocol.receiverDeviceIdDecimal("FF:FF:FF:FF:FF:FF:FF:FF"),
        )
        assertEquals("1", CarPlayBonjourProtocol.receiverDeviceIdDecimal("00:00:00:00:00:01"))

        for (invalid in listOf("", ":::", "GG:BB:CC:DD:EE:FF", "+AABBCC", "AA:BB\r\nCC", "1".repeat(17))) {
            var rejected = false
            try {
                CarPlayBonjourProtocol.connectProbeRequest("192.168.43.1", 7001, "220.68", invalid)
            } catch (_: IllegalArgumentException) {
                rejected = true
            }
            assertTrue("Expected invalid deviceId '$invalid' to be rejected", rejected)
        }
    }

    @Test
    fun openSoftAp_omitsPassphraseParameterIn0x5703And0x4301() {
        val openEndpoint = Iap2WirelessCarPlayEndpoint(
            ssid = "MG4-Open",
            passphrase = "",
            channel = 36,
            security = Iap2WirelessSecurity.NONE,
            ipAddresses = listOf("192.168.43.1"),
            airPlayPort = 7001,
            deviceIdentifier = "AA:BB:CC:DD:EE:FF",
            publicKey = "00".repeat(32),
            sourceVersion = AirPlayConfig.DEFAULT_SOURCE_VERSION,
        )
        val wifiFrame = Iap2WirelessControlClient.accessoryWiFiConfiguration(openEndpoint)
        val wifiReader = Iap2BodyReader.of(wifiFrame)
        assertEquals("MG4-Open", wifiReader.string(1))
        assertNull("Open AP 0x5703 must omit passphrase param 2", wifiReader.optionalString(2))
        assertEquals(0, wifiReader.u8(3))
        assertEquals(36, wifiReader.u8(4))

        val startFrame = Iap2WirelessControlClient.carPlayStartSession(openEndpoint)
        val wirelessGroup = Iap2BodyReader.of(startFrame).group(1)
        assertEquals("MG4-Open", wirelessGroup.string(0))
        assertNull("Open AP 0x4301 group 1 must omit passphrase param 1", wirelessGroup.optionalString(1))
        assertEquals(36, wirelessGroup.u8(2))
        assertEquals(0, wirelessGroup.u8(4))

        // Even if a caller supplies a non-empty passphrase with securityType == 0 (NONE), omit it.
        val openWithStalePass = Iap2WirelessCarPlayEndpoint(
            ssid = "MG4-Open",
            passphrase = "ignored-for-open",
            channel = 40,
            security = Iap2WirelessSecurity.NONE,
            ipAddresses = listOf("192.168.43.1"),
            airPlayPort = 7001,
            deviceIdentifier = "AA:BB:CC:DD:EE:FF",
            publicKey = "00".repeat(32),
            sourceVersion = AirPlayConfig.DEFAULT_SOURCE_VERSION,
        )
        assertNull(Iap2BodyReader.of(Iap2WirelessControlClient.accessoryWiFiConfiguration(openWithStalePass)).optionalString(2))
        assertNull(Iap2BodyReader.of(Iap2WirelessControlClient.carPlayStartSession(openWithStalePass)).group(1).optionalString(1))

        // Secured WPA/WPA2 AP must still include passphrase in both 0x5703 and 0x4301.
        val securedEndpoint = Iap2WirelessCarPlayEndpoint(
            ssid = "MG4-Secured",
            passphrase = "secret-password",
            channel = 44,
            security = Iap2WirelessSecurity.WPA_WPA2,
            ipAddresses = listOf("192.168.43.1"),
            airPlayPort = 7001,
            deviceIdentifier = "AA:BB:CC:DD:EE:FF",
            publicKey = "00".repeat(32),
            sourceVersion = AirPlayConfig.DEFAULT_SOURCE_VERSION,
        )
        assertEquals(
            "secret-password",
            Iap2BodyReader.of(Iap2WirelessControlClient.accessoryWiFiConfiguration(securedEndpoint)).optionalString(2),
        )
        assertEquals(
            "secret-password",
            Iap2BodyReader.of(Iap2WirelessControlClient.carPlayStartSession(securedEndpoint)).group(1).optionalString(1),
        )
    }

    @Test
    fun iap2_identification_wirelessEndpoint_and_evStatusEncodeCleanly() {
        val idConfig = Iap2IdentificationConfig(
            name = "MG4Play",
            modelIdentifier = "MG4Play",
            manufacturer = "MG",
            serialNumber = "MG4-0001",
            firmwareVersion = "0.1.0",
            hardwareVersion = "MT2712",
            carPlayUsbInterfaceNumber = 0,
            wireless = Iap2WirelessIdentification("11:22:33:44:55:66", "MG4-AP"),
            vehicleStatusEnabled = true,
            chargingConnectors = EvChargingConnectors.CCS2_TYPE2,
        )
        val idFrame = Iap2IdentificationClient.identificationInformation(idConfig)
        assertEquals(Iap2IdentificationClient.IDENTIFICATION_INFORMATION, idFrame.messageId)
        val wire = Iap2CsmFramer.encodeFrame(idFrame.messageId, idFrame.payload)
        val decoded = Iap2CsmFramer().offer(wire).single()
        assertEquals(idFrame.messageId, decoded.messageId)

        val endpoint = Iap2WirelessCarPlayEndpoint(
            ssid = "MG4-AP",
            passphrase = "password1234",
            channel = 36,
            security = Iap2WirelessSecurity.WPA_WPA2,
            ipAddresses = listOf("192.168.43.1", "fe80::1"),
            airPlayPort = 7001,
            deviceIdentifier = "AA:BB:CC:DD:EE:FF",
            publicKey = "00".repeat(32),
            sourceVersion = AirPlayConfig.DEFAULT_SOURCE_VERSION,
        )
        val wifiFrame = Iap2WirelessControlClient.accessoryWiFiConfiguration(endpoint)
        assertEquals(0x5703, wifiFrame.messageId)
        val startFrame = Iap2WirelessControlClient.carPlayStartSession(endpoint)
        assertEquals(0x4301, startFrame.messageId)

        val evFrame = Iap2VehicleStatus.update(
            VehicleStatusSnapshot(
                rangeKm = 320,
                rangeWarning = false,
                batteryPercent = 78.5,
                currentChargeWh = 48_000L,
                maxChargeWh = 61_700L,
                maxRangeKm = 435,
                charging = false,
            ),
        )
        assertEquals(Iap2VehicleStatus.VEHICLE_STATUS_UPDATE, evFrame.messageId)
        val reader = Iap2BodyReader.of(evFrame)
        assertEquals(320, reader.u16(11))
        assertEquals(78_500L, reader.u32(24))
    }

    @Test
    fun pairingStore_and_screenCodec_and_iap2AuthMessagesWork() {
        val store = PairingStore()
        val pk = ByteArray(32) { it.toByte() }
        store.save("controller-1", pk)
        assertArrayEquals(pk, store.get("controller-1"))

        val avccFrame = byteArrayOf(0, 0, 0, 2, 0x65, 0x88.toByte())
        val annexB = ScreenCodec.lengthPrefixedToAnnexB(avccFrame.copyOf())
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte()), annexB)

        val certFrame = Iap2AuthenticationMessages.accessoryCertificate(byteArrayOf(0x30, 0x01))
        assertEquals(0xAA01, certFrame.messageId)
    }

    @Test
    fun securityHardening_rejectsOversizedRtspAndCyclicBplistAndAllowsOpenHotspot() {
        // Oversized RTSP Content-Length must be rejected cleanly (prevent OOM in system service).
        val oversized = "POST /info RTSP/1.0\r\nCSeq: 1\r\nContent-Length: 99999999\r\n\r\n"
            .toByteArray(Charsets.US_ASCII)
        var rtspRejected = false
        try {
            RtspMessage.parseMessages(oversized)
        } catch (_: IllegalArgumentException) {
            rtspRejected = true
        }
        assertTrue(rtspRejected)

        // Cyclic bplist object (array[0] -> self) must throw IllegalArgumentException, not StackOverflowError.
        val cyclic = ByteArray(8 + 2 + 1 + 32)
        "bplist00".toByteArray(Charsets.US_ASCII).copyInto(cyclic, 0)
        cyclic[8] = 0xa1.toByte() // 1-element array
        cyclic[9] = 0x00 // ref -> object 0 (self!)
        cyclic[10] = 0x08 // offset of object 0 = 8
        val trailer = cyclic.size - 32
        cyclic[trailer + 6] = 1 // offsetSize
        cyclic[trailer + 7] = 1 // refSize
        cyclic[trailer + 15] = 1 // numObjects = 1
        cyclic[trailer + 23] = 0 // topObject = 0
        cyclic[trailer + 31] = 10 // offsetTable = 10
        var bplistRejected = false
        try {
            BplistCodec.decode(cyclic)
        } catch (_: IllegalArgumentException) {
            bplistRejected = true
        }
        assertTrue(bplistRejected)

        // Open (passwordless) SoftAP must encode 0x4301 without throwing.
        val openEndpoint = Iap2WirelessCarPlayEndpoint(
            ssid = "MG4-Open",
            passphrase = "",
            channel = 36,
            security = Iap2WirelessSecurity.NONE,
            ipAddresses = listOf("192.168.43.1"),
            airPlayPort = 7001,
            deviceIdentifier = "AA:BB:CC:DD:EE:FF",
            publicKey = "00".repeat(32),
            sourceVersion = AirPlayConfig.DEFAULT_SOURCE_VERSION,
        )
        assertEquals(0x4301, Iap2WirelessControlClient.carPlayStartSession(openEndpoint).messageId)
    }

    @Test
    fun wirelessWifiConfig_encodesBssidWhenPresentAndOmitsWhenNull() {
        val rawBssid = byteArrayOf(0xC6.toByte(), 0xBB.toByte(), 0x4C, 0x34, 0xD5.toByte(), 0xDA.toByte())
        val withBssid = Iap2WirelessCarPlayEndpoint(
            ssid = "MG4-AP",
            passphrase = "password1234",
            channel = 36,
            security = Iap2WirelessSecurity.WPA_WPA2,
            ipAddresses = listOf("192.168.43.1"),
            airPlayPort = 7001,
            deviceIdentifier = "AA:BB:CC:DD:EE:FF",
            publicKey = "00".repeat(32),
            sourceVersion = AirPlayConfig.DEFAULT_SOURCE_VERSION,
            bssid = rawBssid,
        )
        // Mutating caller buffer must not mutate endpoint.
        rawBssid[0] = 0x00
        val encodedWith = Iap2WirelessControlClient.accessoryWiFiConfiguration(withBssid)
        val readerWith = Iap2BodyReader.of(encodedWith)
        assertArrayEquals(
            byteArrayOf(0xC6.toByte(), 0xBB.toByte(), 0x4C, 0x34, 0xD5.toByte(), 0xDA.toByte()),
            readerWith.optionalBytes(0),
        )
        assertEquals("MG4-AP", readerWith.string(1))

        val withoutBssid = Iap2WirelessCarPlayEndpoint(
            ssid = "MG4-AP",
            passphrase = "password1234",
            channel = 36,
            security = Iap2WirelessSecurity.WPA_WPA2,
            ipAddresses = listOf("192.168.43.1"),
            airPlayPort = 7001,
            deviceIdentifier = "AA:BB:CC:DD:EE:FF",
            publicKey = "00".repeat(32),
            sourceVersion = AirPlayConfig.DEFAULT_SOURCE_VERSION,
        )
        val readerWithout = Iap2BodyReader.of(Iap2WirelessControlClient.accessoryWiFiConfiguration(withoutBssid))
        assertNull(readerWithout.optionalBytes(0))

        var rejectedBadLen = false
        try {
            Iap2WirelessCarPlayEndpoint(
                ssid = "MG4-AP",
                passphrase = "password1234",
                channel = 36,
                security = Iap2WirelessSecurity.WPA_WPA2,
                ipAddresses = listOf("192.168.43.1"),
                airPlayPort = 7001,
                deviceIdentifier = "AA:BB:CC:DD:EE:FF",
                publicKey = "00".repeat(32),
                sourceVersion = AirPlayConfig.DEFAULT_SOURCE_VERSION,
                bssid = byteArrayOf(1, 2, 3),
            )
        } catch (_: IllegalArgumentException) {
            rejectedBadLen = true
        }
        assertTrue(rejectedBadLen)

        val avail = Iap2Messages.buildRaw(0x4300) {
            group(0) { u8(0, 0) }
            group(1) { u8(0, 1) }
        }
        assertEquals(
            "iap2 4300 wirelessAvailable=true wiredAvailable=false",
            Iap2WirelessControlClient.carPlayAvailabilitySummary(avail.payload),
        )
        assertTrue(
            Iap2WirelessControlClient.carPlayAvailabilitySummary(byteArrayOf(0x00, 0x01))
                .startsWith("iap2 4300 decode failed:"),
        )
    }

    @Test
    fun wiredControlClient_lazyEndpointProviderHandlesNullAndNonNull() {
        val mfi = object : MfiAuthenticator {
            override fun protocolMajor(): Int = 3
            override fun readCertificate(maximumOutputLength: Int): ByteArray = byteArrayOf(0x30, 0x01)
            override fun signChallenge(challenge: ByteArray): ByteArray = ByteArray(64) { 0x42 }
            override fun deviceId(): Long = 0x300L
            override fun readCertificateSerialNumber(): ByteArray = byteArrayOf(1, 2, 3, 4)
        }
        val idConfig = Iap2IdentificationConfig(
            name = "MG4Play",
            modelIdentifier = "MG4Play",
            manufacturer = "MG",
            serialNumber = "MG4-0001",
            firmwareVersion = "0.1.0",
            hardwareVersion = "MT2712",
            carPlayUsbInterfaceNumber = 0,
            vehicleStatusEnabled = false,
            chargingConnectors = EvChargingConnectors.CCS2_TYPE2,
        )
        val (clientStream, peerStream) = inMemoryDuplexPair()
        val clientSession = Iap2Session.open(clientStream, traceContext = "test-client")
        val peerSession = Iap2Session.openWireless(peerStream, traceContext = "test-peer")
        val progress = java.util.Collections.synchronizedList(mutableListOf<String>())
        val startSessionsRx = AtomicInteger(0)
        val providerCalls = AtomicInteger(0)
        val peerError = AtomicReference<Throwable?>(null)
        val peerDone = java.util.concurrent.CountDownLatch(1)
        val clientDone = java.util.concurrent.CountDownLatch(1)
        val resolvedEndpoint = Iap2WiredCarPlayEndpoint(
            ipv6Addresses = listOf("fe80::1"),
            airPlayPort = 7001,
            publicKey = "00".repeat(32),
            sourceVersion = AirPlayConfig.DEFAULT_SOURCE_VERSION,
            deviceIdentifier = "AA:BB:CC:DD:EE:FF",
        )

        val peerThread = Thread {
            try {
                assertTrue(peerSession.awaitReady(2_000))
                // Identification
                val startId = Iap2Messages.buildRaw(0x1d00) {}
                peerSession.send(startId, 2_000)
                assertEquals(0x1d01, peerSession.recv(2_000)!!.messageId)
                peerSession.send(Iap2Messages.buildRaw(0x1d02) {}, 2_000)

                // MFi
                peerSession.send(Iap2Messages.buildRaw(0xaa00) {}, 2_000)
                assertEquals(0xaa01, peerSession.recv(2_000)!!.messageId)
                peerSession.send(Iap2Messages.buildRaw(0xaa02) { bytes(0, byteArrayOf(1, 2, 3, 4)) }, 2_000)
                assertEquals(0xaa03, peerSession.recv(2_000)!!.messageId)
                peerSession.send(Iap2Messages.buildRaw(0xaa05) {}, 2_000)

                // Drain the first 4 setup frames (peer's WIRELESS_LINK_CONFIG has maxOutgoing=4, so
                // the client pauses after 4 in-flight frames until the peer emits an ACK via 0x4300).
                val setupIds = mutableListOf<Int>()
                repeat(4) { idx ->
                    val frame = peerSession.recv(2_000)
                        ?: throw AssertionError("Timed out waiting for setup frame #$idx (seen=${setupIds.map { "0x${it.toString(16)}" }})")
                    setupIds.add(frame.messageId)
                }
                assertEquals(
                    listOf(0xae03, 0x5000, 0x5200, 0xae00),
                    setupIds,
                )

                // First 0x4300: ACKs window (unblocking 0x4157 & 0x4154); endpointProvider returns null -> no 0x4301
                peerSession.send(Iap2Messages.buildRaw(0x4300) { group(0) { u8(0, 1) } }, 2_000)
                val fifthSub = peerSession.recv(2_000)
                assertNotNull("Expected 5th setup frame 0x4157", fifthSub)
                assertEquals(0x4157, fifthSub!!.messageId)
                val lastSub = peerSession.recv(2_000)
                assertNotNull("Expected 6th setup frame 0x4154", lastSub)
                assertEquals(0x4154, lastSub!!.messageId)
                val unexpected = peerSession.recv(250)
                assertNull("Expected no 0x4301 when provider returns null", unexpected)

                // Second 0x4300: endpointProvider returns endpoint -> receives 0x4301
                peerSession.send(Iap2Messages.buildRaw(0x4300) { group(0) { u8(0, 1) } }, 2_000)
                val reply = peerSession.recv(2_000)
                assertNotNull(reply)
                assertEquals(0x4301, reply!!.messageId)
                startSessionsRx.incrementAndGet()
            } catch (t: Throwable) {
                peerError.set(t)
            } finally {
                peerDone.countDown()
                clientDone.await(3, TimeUnit.SECONDS)
                peerSession.close()
            }
        }.apply { isDaemon = true; start() }

        val closer = Thread {
            if (peerDone.await(4, TimeUnit.SECONDS)) {
                try {
                    clientSession.close()
                } catch (_: Exception) {
                }
            }
        }.apply { isDaemon = true; start() }

        val result = try {
            Iap2WiredControlClient(clientSession, Iap2MfiAuthenticationClient(mfi)).run(
                identification = idConfig,
                endpointProvider = {
                    if (providerCalls.incrementAndGet() == 1) null else resolvedEndpoint
                },
                availableCurrentMilliAmps = 1_500,
                timeoutMillis = 5_000,
                onProgress = { progress.add(it) },
            )
        } catch (t: Throwable) {
            val pErr = peerError.get()
            if (pErr != null) {
                throw AssertionError("Peer failed: ${pErr.message}", pErr)
            }
            throw t
        } finally {
            clientDone.countDown()
            clientSession.close()
            closer.join(2_000)
            peerThread.join(3_000)
        }

        assertNull("Peer failed: ${peerError.get()}", peerError.get())
        assertEquals(Iap2WiredControlTerminal.CHANNEL_CLOSED, result.terminal)
        assertEquals(1, startSessionsRx.get())
        assertEquals(1, result.carPlayStartSessionsSent)
        assertEquals(2, providerCalls.get())
        assertTrue(progress.any { it.contains("iap2 0x4301 skipped: wired usb0 endpoint not ready") })
        assertTrue(progress.any { it.contains("iap2 tx=0x4301 carplay-start-session") })
    }

    @Test
    fun carPlayBonjour_remainingControlProbeDelayComputesWaitAccurately() {
        assertEquals(0L, CarPlayBonjour.remainingControlProbeDelayMillis(registeredAtNs = 0L, nowNs = 5_000L, delayMillis = 1_000L))
        assertEquals(0L, CarPlayBonjour.remainingControlProbeDelayMillis(registeredAtNs = 1_000_000L, nowNs = 2_000_000L, delayMillis = 0L))
        assertEquals(
            1_000L,
            CarPlayBonjour.remainingControlProbeDelayMillis(
                registeredAtNs = 10_000_000L,
                nowNs = 10_000_000L,
                delayMillis = CarPlayBonjour.DEFAULT_CONTROL_PROBE_DELAY_MS,
            ),
        )
        assertEquals(
            250L,
            CarPlayBonjour.remainingControlProbeDelayMillis(
                registeredAtNs = 0L.plus(1_000_000L),
                nowNs = 751_000_000L,
                delayMillis = 1_000L,
            ),
        )
        assertEquals(
            1L,
            CarPlayBonjour.remainingControlProbeDelayMillis(
                registeredAtNs = 1_000_000L,
                nowNs = 1_000_999_999L,
                delayMillis = 1_000L,
            ),
        )
        assertEquals(
            0L,
            CarPlayBonjour.remainingControlProbeDelayMillis(
                registeredAtNs = 1_000_000L,
                nowNs = 1_001_000_000L,
                delayMillis = 1_000L,
            ),
        )
    }

    private fun inMemoryDuplexPair(): Pair<BlockingDuplexByteStream, BlockingDuplexByteStream> {
        val aToB = LinkedBlockingQueue<Byte>()
        val bToA = LinkedBlockingQueue<Byte>()
        val aClosed = AtomicBoolean(false)
        val bClosed = AtomicBoolean(false)

        fun stream(
            rx: LinkedBlockingQueue<Byte>,
            tx: LinkedBlockingQueue<Byte>,
            selfClosed: AtomicBoolean,
            peerClosed: AtomicBoolean,
        ) = object : BlockingDuplexByteStream {
            override fun send(data: ByteArray) {
                if (selfClosed.get()) throw java.io.IOException("closed")
                if (peerClosed.get()) return
                for (b in data) tx.offer(b)
            }

            override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? {
                if (selfClosed.get()) return ByteArray(0)
                val first = rx.poll(timeoutMillis, TimeUnit.MILLISECONDS)
                    ?: return if (selfClosed.get() || peerClosed.get()) ByteArray(0) else null
                val out = ByteArrayOutputStream(minOf(maxBytes, 256))
                out.write(first.toInt() and 0xff)
                while (out.size() < maxBytes) {
                    val next = rx.poll() ?: break
                    out.write(next.toInt() and 0xff)
                }
                return out.toByteArray()
            }

            override fun close() {
                selfClosed.set(true)
            }
        }

        return stream(bToA, aToB, aClosed, bClosed) to stream(aToB, bToA, bClosed, aClosed)
    }

    private fun readU32Be(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xff) shl 24) or
            ((bytes[offset + 1].toInt() and 0xff) shl 16) or
            ((bytes[offset + 2].toInt() and 0xff) shl 8) or
            (bytes[offset + 3].toInt() and 0xff)
}
