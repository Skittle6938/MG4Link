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
import com.mg4play.carplay.protocol.iap2.wire.Iap2CsmFramer
import com.mg4play.carplay.protocol.network.CarPlayBonjourProtocol
import com.mg4play.carplay.protocol.transport.EvChargingConnectors
import com.mg4play.carplay.protocol.transport.Iap2IdentificationClient
import com.mg4play.carplay.protocol.transport.Iap2IdentificationConfig
import com.mg4play.carplay.protocol.transport.Iap2VehicleStatus
import com.mg4play.carplay.protocol.transport.Iap2WirelessCarPlayEndpoint
import com.mg4play.carplay.protocol.transport.Iap2WirelessControlClient
import com.mg4play.carplay.protocol.transport.Iap2WirelessIdentification
import com.mg4play.carplay.protocol.transport.Iap2WirelessSecurity
import com.mg4play.carplay.protocol.transport.VehicleStatusSnapshot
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
        assertTrue(probe.contains("AirPlay-Receiver-Device-ID: AABBCCDDEEFF"))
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

    private fun readU32Be(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xff) shl 24) or
            ((bytes[offset + 1].toInt() and 0xff) shl 16) or
            ((bytes[offset + 2].toInt() and 0xff) shl 8) or
            (bytes[offset + 3].toInt() and 0xff)
}
