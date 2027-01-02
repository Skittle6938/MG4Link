package com.mg4play.carplay.protocol.airplay

import com.mg4play.carplay.mfi.MfiAuthenticator
import java.io.IOException
import java.math.BigInteger
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AirPlayProtocolFixesTest {

    @Test
    fun bplistCodec_encodesAndDecodesAllUnsignedBitLengthsIncluding17To23And33To55() {
        val values = listOf(
            BigInteger.ZERO,
            BigInteger.ONE,
            BigInteger.valueOf(0x7fL),
            BigInteger.valueOf(0x80L),
            BigInteger.valueOf(0xffL),
            BigInteger.valueOf(0x100L),
            BigInteger.valueOf(0x8000L),
            BigInteger.valueOf(0xffffL),
            // 17..23 bit values that previously threw IndexOutOfBoundsException
            BigInteger.valueOf(0x1_0000L),
            BigInteger.valueOf(0x12_3456L),
            BigInteger.valueOf(0x7f_ffffL),
            BigInteger.valueOf(0x80_0000L),
            BigInteger.valueOf(0xffff_ffffL),
            // 33..55 bit values (e.g. uptime NTP timestamps) that previously crashed POST /feedback
            BigInteger.valueOf(0x1_0000_0000L),
            BigInteger.valueOf(0x12_3456_789aL),
            BigInteger.valueOf(0x7f_ffff_ffff_ffffL),
            BigInteger.valueOf(0x80_0000_0000_0000L),
            BigInteger.valueOf(Long.MAX_VALUE),
            BigInteger("8000000000000000", 16),
            BigInteger("ffffffffffffffff", 16),
        )

        for (value in values) {
            val encoded = BplistCodec.encode(linkedMapOf("v" to value))
            val decoded = BplistCodec.decode(encoded) as Map<*, *>
            val decimal = unsignedPlistDecimal(decoded["v"])
            assertEquals("Mismatch for bitLength=${value.bitLength()} value=$value", value.toString(), decimal)
        }
    }

    @Test
    fun bplistCodec_decodes16Byte0x14Unsigned64BitIntegersFromIos() {
        val targets = listOf(
            BigInteger("8000000000000000", 16), // 2^63
            BigInteger("f123456789abcdef", 16),
            BigInteger("ffffffffffffffff", 16), // 2^64 - 1
        )
        for (expected in targets) {
            val plist = buildSingleObject0x14Bplist(expected)
            val decoded = BplistCodec.decode(plist)
            assertTrue("Expected BigInteger for 0x14, got ${decoded?.javaClass}", decoded is BigInteger)
            assertEquals(expected, decoded)
            assertEquals(expected.toString(), unsignedPlistDecimal(decoded))

            // Verify re-encoding via unsignedPlistInteger works without error.
            val reencoded = BplistCodec.encode(linkedMapOf("streamConnectionID" to unsignedPlistInteger(decoded)))
            val roundTripped = BplistCodec.decode(reencoded) as Map<*, *>
            assertEquals(expected.toString(), unsignedPlistDecimal(roundTripped["streamConnectionID"]))
        }
    }

    @Test
    fun bplistCodec_encodesNegativeIntegersAs0x13SignedNot0x23Real() {
        val negatives = listOf(-1, -17221, -12911, Int.MIN_VALUE, Long.MIN_VALUE)
        for (value in negatives) {
            val encoded = BplistCodec.encode(value)
            // First object immediately follows the 8-byte "bplist00" header.
            assertEquals(
                "Expected 0x13 signed 64-bit int marker for $value",
                0x13,
                encoded[8].toInt() and 0xff,
            )
            val decoded = BplistCodec.decode(encoded)
            assertTrue("Expected Long for $value, got ${decoded?.javaClass}", decoded is Long)
            assertEquals(value.toLong(), decoded)
        }

        // Verify /info modes speechMode = -1 encodes as integer, not Real.
        val config = AirPlayConfig(
            deviceName = "MG4Play",
            deviceId = "AA:BB:CC:DD:EE:FF",
            btMac = "11:22:33:44:55:66",
            main = AirPlayDisplayConfig(1280, 720),
        )
        val decodedInfo = BplistCodec.decode(BplistCodec.encode(AirPlayInfoPlist.build(config))) as Map<*, *>
        val modes = decodedInfo["modes"] as Map<*, *>
        val appStates = modes["appStates"] as List<*>
        val speechState = appStates.filterIsInstance<Map<*, *>>().first { it["appStateID"] == 1L }
        assertEquals(-1L, speechState["speechMode"])
    }

    @Test
    fun ntpClock_ntpFromNanosMasksNegativeAndOverflowAsUnsigned64Bit() {
        val samples = listOf(
            Long.MIN_VALUE,
            -1_000_000_000_000L,
            -500_000_000L,
            -1L,
            0L,
            1_500_000_000L,
            86_400_000_000_000L,
            Long.MAX_VALUE,
        )
        for (ns in samples) {
            val ntp = ntpFromNanos(ns)
            assertTrue("Expected non-negative NTP for ns=$ns, got $ntp", ntp.signum() >= 0)
            assertTrue("Expected <= 64 bits for ns=$ns, got ${ntp.bitLength()}", ntp.bitLength() <= 64)
            // Must serialize cleanly into bplist for POST /feedback.
            val encoded = BplistCodec.encode(linkedMapOf("timestamp" to ntp))
            val decoded = BplistCodec.decode(encoded) as Map<*, *>
            assertEquals(ntp.toString(), unsignedPlistDecimal(decoded["timestamp"]))
        }
    }

    @Test
    fun ntpClock_listenBindsExplicitLocalAddress() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val clock = NtpClock()
        try {
            val port = clock.listen(loopback)
            assertTrue(port in 1..65535)
            assertEquals(loopback, clock.localAddress)
        } finally {
            clock.close()
        }
    }

    @Test
    fun pairVerifyAndPairSetup_returnEvenServerStatesOnExceptionsAndClearStaleKey() {
        val identity = AirPlayIdentity.generate()
        val pairings = PairingStore()

        // PairVerify: valid M1 followed by corrupted M3 ciphertext must return server state 4 (never 3).
        val verify = PairVerify(identity, pairings)
        val clientEph = AirPlayCrypto.x25519Generate()
        val m2 = Tlv8Codec.decode(
            verify.handle(
                Tlv8Codec.encode(
                    listOf(
                        Tlv8Item(0x06, byteArrayOf(1)),
                        Tlv8Item(0x03, clientEph.publicKey),
                    ),
                ),
            ),
        )
        assertEquals(2, m2[0x06]?.firstOrNull()?.toInt()?.and(0xff))

        val badM3 = Tlv8Codec.encode(
            listOf(
                Tlv8Item(0x06, byteArrayOf(3)),
                Tlv8Item(0x05, ByteArray(32) { 0x5a }), // triggers InvalidCipherTextException in chachaOpen
            ),
        )
        val m4Err = Tlv8Codec.decode(verify.handle(badM3))
        assertEquals(4, m4Err[0x06]?.firstOrNull()?.toInt()?.and(0xff))
        assertEquals(2, m4Err[0x07]?.firstOrNull()?.toInt()?.and(0xff))
        assertFalse(verify.isVerified)

        // PairSetup: corrupted M3 and M5 must return even server states 4 and 6; restarting M1 clears sessionKey.
        val setup = PairSetup(identity, pairings)
        val setupM2 = Tlv8Codec.decode(setup.handle(Tlv8Codec.encode(listOf(Tlv8Item(0x06, byteArrayOf(1))))))
        assertEquals(2, setupM2[0x06]?.firstOrNull()?.toInt()?.and(0xff))

        val badSetupM3 = Tlv8Codec.encode(
            listOf(
                Tlv8Item(0x06, byteArrayOf(3)),
                Tlv8Item(0x03, ByteArray(0)), // bad SRP key
                Tlv8Item(0x04, ByteArray(4)),
            ),
        )
        val setupM4Err = Tlv8Codec.decode(setup.handle(badSetupM3))
        assertEquals(4, setupM4Err[0x06]?.firstOrNull()?.toInt()?.and(0xff))
        assertEquals(2, setupM4Err[0x07]?.firstOrNull()?.toInt()?.and(0xff))

        // Restarting M1 must succeed and leave M5 rejected with state 6.
        val setupRestartM2 = Tlv8Codec.decode(setup.handle(Tlv8Codec.encode(listOf(Tlv8Item(0x06, byteArrayOf(1))))))
        assertEquals(2, setupRestartM2[0x06]?.firstOrNull()?.toInt()?.and(0xff))
        val badSetupM5 = Tlv8Codec.encode(
            listOf(
                Tlv8Item(0x06, byteArrayOf(5)),
                Tlv8Item(0x05, ByteArray(32) { 0x33 }),
            ),
        )
        val setupM6Err = Tlv8Codec.decode(setup.handle(badSetupM5))
        assertEquals(6, setupM6Err[0x06]?.firstOrNull()?.toInt()?.and(0xff))
        assertEquals(2, setupM6Err[0x07]?.firstOrNull()?.toInt()?.and(0xff))
        assertFalse(setup.complete)
    }

    @Test
    fun audioStreamCodec_preservesNegotiatedOpusSampleRates() {
        val opus16 = AudioStreamCodec.fromFormatBits(0x10000000L, 100, "telephony")
        assertEquals(AudioCodecKind.OPUS, opus16.codec)
        assertEquals(16_000, opus16.sampleRate)
        assertEquals(1, opus16.channels)

        val opus24 = AudioStreamCodec.fromFormatBits(0x20000000L, 100, "speechrecognition")
        assertEquals(AudioCodecKind.OPUS, opus24.codec)
        assertEquals(24_000, opus24.sampleRate)

        val opus48 = AudioStreamCodec.fromFormatBits(0x40000000L, 100, "speechrecognition")
        assertEquals(AudioCodecKind.OPUS, opus48.codec)
        assertEquals(48_000, opus48.sampleRate)
    }

    @Test
    fun airPlayInfoPlist_includesInitialNightModeParameter() {
        val baseConfig = AirPlayConfig(
            deviceName = "MG4Play",
            deviceId = "AA:BB:CC:DD:EE:FF",
            btMac = "11:22:33:44:55:66",
            main = AirPlayDisplayConfig(1280, 720),
        )
        assertEquals(false, AirPlayInfoPlist.build(baseConfig)["nightMode"])
        assertEquals(true, AirPlayInfoPlist.build(baseConfig, nightMode = true)["nightMode"])
        assertEquals(true, AirPlayInfoPlist.build(baseConfig.copy(nightMode = true))["nightMode"])
    }

    @Test
    fun airPlayHid_touchReportPlacesContactsBySlotIdWithoutTeleporting() {
        // Only slot 1 remains down after slot 0 lifted.
        val report = AirPlayHid.touchReport(listOf(AirPlayContact(id = 1, x = 800.0, y = 400.0, down = true)))
        assertEquals(12, report.size)
        // Slot 0 must remain UP at (0, 0).
        assertEquals(0, report[0].toInt() and 0xff)
        assertEquals(0, report[1].toInt() and 0xff)
        assertEquals(0, readU16Le(report, 2))
        assertEquals(0, readU16Le(report, 4))
        // Slot 1 must remain DOWN at (800, 400).
        assertEquals(1, report[6].toInt() and 0xff)
        assertEquals(1, report[7].toInt() and 0xff)
        assertEquals(800, readU16Le(report, 8))
        assertEquals(400, readU16Le(report, 10))
    }

    @Test
    fun iapTunnel_notifiesOnClosedWithNullOnCleanPeerEof() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val tunnel = IapTunnel(readKey = ByteArray(32) { 1 }, bindAddress = loopback)
        val opened = CountDownLatch(1)
        val closedLatch = CountDownLatch(1)
        val closedCause = AtomicReference<Throwable?>(IllegalStateException("sentinel"))

        try {
            val port = tunnel.listen(
                object : IapTunnel.Listener {
                    override fun onOpen(remoteAddress: String?) {
                        opened.countDown()
                    }

                    override fun onClosed(cause: Throwable?) {
                        closedCause.set(cause)
                        closedLatch.countDown()
                    }
                },
            )
            Socket(loopback, port).use { sock ->
                assertTrue("Expected peer open", opened.await(2, TimeUnit.SECONDS))
                // Closing immediately triggers clean TCP peer EOF (read < 0).
                sock.shutdownOutput()
            }
            assertTrue("Expected onClosed on clean EOF", closedLatch.await(2, TimeUnit.SECONDS))
            assertNull("Expected null cause on clean peer EOF", closedCause.get())
        } finally {
            tunnel.close()
        }
    }

    @Test
    fun mfiSapAuthSetup_propagatesIoExceptionWithStageDiagnostic() {
        val failingCertMfi = object : MfiAuthenticator {
            override fun protocolMajor(): Int = 3
            override fun readCertificate(maximumOutputLength: Int): ByteArray = throw IOException("socket reset")
            override fun signChallenge(challenge: ByteArray): ByteArray = ByteArray(64)
            override fun deviceId(): Long = 0x300L
            override fun readCertificateSerialNumber(): ByteArray = ByteArray(4)
        }
        val request = byteArrayOf(0x01) + AirPlayCrypto.x25519Generate().publicKey
        try {
            MfiSapAuthSetup.handle(request, failingCertMfi)
            fail("Expected IOException from readCertificate")
        } catch (error: IOException) {
            assertTrue(error.message.orEmpty().contains("readCertificate"))
        }

        val failingSignMfi = object : MfiAuthenticator {
            override fun protocolMajor(): Int = 3
            override fun readCertificate(maximumOutputLength: Int): ByteArray = byteArrayOf(0x30, 0x01)
            override fun signChallenge(challenge: ByteArray): ByteArray = throw IOException("i2c timeout")
            override fun deviceId(): Long = 0x300L
            override fun readCertificateSerialNumber(): ByteArray = ByteArray(4)
        }
        try {
            MfiSapAuthSetup.handle(request, failingSignMfi)
            fail("Expected IOException from signChallenge")
        } catch (error: IOException) {
            assertTrue(error.message.orEmpty().contains("signChallenge"))
        }
    }

    @Test
    fun teardownStreams_parsesAudioTypeAndUnsignedConnectionIdAndFiltersNonIapData() {
        val highConnId = BigInteger("f123456789abcdef", 16)
        val parsed = teardownStreams(
            linkedMapOf(
                "streams" to listOf(
                    linkedMapOf("type" to 100L, "audioType" to "Alert", "streamConnectionID" to highConnId),
                    linkedMapOf("type" to 130L, "streamID" to 3L), // video-in-car data stream -> filtered out
                    linkedMapOf("type" to 130L, "streamID" to 1L), // iAP tunnel -> kept
                ),
            ),
        )
        assertNotNull(parsed)
        assertEquals(2, parsed!!.size)
        assertEquals(
            TeardownStream(
                type = 100,
                streamId = null,
                streamConnectionId = highConnId.toString(),
                audioType = "alert",
            ),
            parsed[0],
        )
        assertEquals(TeardownStream(type = 130, streamId = 1L), parsed[1])
        assertNull(teardownStreams(emptyMap<String, Any?>()))
    }

    private fun buildSingleObject0x14Bplist(unsigned64: BigInteger): ByteArray {
        val raw = unsigned64.toByteArray()
        val body16 = ByteArray(16)
        val copyLen = minOf(raw.size, 16)
        raw.copyInto(body16, destinationOffset = 16 - copyLen, startIndex = raw.size - copyLen, endIndex = raw.size)

        val out = ByteArray(8 + 1 + 16 + 1 + 32)
        "bplist00".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        out[8] = 0x14.toByte()
        body16.copyInto(out, 9)
        val offsetTable = 25
        out[offsetTable] = 8 // offset of object 0
        val trailer = out.size - 32
        out[trailer + 6] = 1 // offsetSize
        out[trailer + 7] = 1 // refSize
        out[trailer + 15] = 1 // numObjects
        out[trailer + 23] = 0 // topObject
        out[trailer + 31] = offsetTable.toByte()
        return out
    }

    private fun readU16Le(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8)
}
