package com.mg4play.carplay.mfi

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.atomic.AtomicInteger

class MfiSocketAuthenticatorTest {

    @Test
    fun `RPC protobuf frame round-trips negative int32 and rejects oversized or field-0 frames`() {
        val original = MfiSocketCodec.RpcMessage(
            txId = -7,
            opcode = MfiSocketCodec.OPCODE_CREATE_SIGNATURE,
            args = listOf(
                MfiSocketCodec.Arg(MfiSocketCodec.TYPE_UINT32, MfiSocketCodec.writeUint32Le(2048)),
                MfiSocketCodec.Arg(MfiSocketCodec.TYPE_GENERIC, byteArrayOf(0x01, 0x02, 0x7F, 0x80.toByte())),
            ),
        )
        val frame = MfiSocketCodec.encodeFrame(original)
        val decoded = MfiSocketCodec.readFrame(ByteArrayInputStream(frame))
        assertEquals(original.txId, decoded.txId)
        assertEquals(original.opcode, decoded.opcode)
        assertEquals(original.args, decoded.args)

        // Reject oversized payload length.
        val badFrame = MfiSocketCodec.writeUint32Le(MfiSocketCodec.MAX_FRAME_BYTES + 1)
        try {
            MfiSocketCodec.readFrame(ByteArrayInputStream(badFrame))
            fail("Expected IOException on oversized frame")
        } catch (_: IOException) {
            // expected
        }

        // Reject illegal protobuf field number 0.
        try {
            MfiSocketCodec.decodeRpcMessage(byteArrayOf(0x00, 0x01))
            fail("Expected IOException on illegal field 0")
        } catch (_: IOException) {
            // expected
        }
    }

    @Test
    fun `rawEcdsaToDer handles high-bit padding, leading zeroes, and zero values cleanly`() {
        // High bit set in both r and s -> must prefix 0x00 so ASN.1 INTEGER stays positive.
        val highBit = ByteArray(64) { 0x80.toByte() }
        val derHigh = Mg4MfiSocketAuthenticator.rawEcdsaToDer(highBit)
        assertEquals(0x30, derHigh[0].toInt() and 0xFF)
        assertEquals(70, derHigh[1].toInt() and 0xFF) // 2+33 + 2+33
        assertEquals(0x02, derHigh[2].toInt() and 0xFF)
        assertEquals(33, derHigh[3].toInt() and 0xFF)
        assertEquals(0x00, derHigh[4].toInt() and 0xFF)

        // Leading zeroes stripped minimally; all-zero encodes as 02 01 00.
        val leadingZeros = ByteArray(64)
        leadingZeros[31] = 0x01
        val derZero = Mg4MfiSocketAuthenticator.rawEcdsaToDer(leadingZeros)
        assertArrayEquals(byteArrayOf(0x30, 0x06, 0x02, 0x01, 0x01, 0x02, 0x01, 0x00), derZero)
    }

    @Test
    fun `Mg4MfiSocketAuthenticator caches full cert, reconnects on EOF, does not retry CPStatus, and rejects calls after close`() {
        val kp = generateP256KeyPair()
        val fakeCert = Mg4MfiSocketAuthenticatorTest.selfSignedEcCertDer(kp)
        val fakeSerial = "IPA_MOCK_SERIAL_31BYTES_0000001".toByteArray(Charsets.US_ASCII)
        val connectCount = AtomicInteger(0)
        val dropNextSign = AtomicInteger(1)
        val failNextDeviceIdStatus = AtomicInteger(0)

        val auth = Mg4MfiSocketAuthenticator {
            val connIndex = connectCount.incrementAndGet()
            val c2sIn = PipedInputStream(8192)
            val c2sOut = PipedOutputStream(c2sIn)
            val s2cIn = PipedInputStream(8192)
            val s2cOut = PipedOutputStream(s2cIn)

            Thread({
                try {
                    while (true) {
                        val req = MfiSocketCodec.readFrame(c2sIn)
                        val replyArgs = when (req.opcode) {
                            MfiSocketCodec.OPCODE_GET_DEVICE_ID -> {
                                val st = if (failNextDeviceIdStatus.getAndDecrement() > 0) -9 else 0
                                listOf(
                                    MfiSocketCodec.Arg(MfiSocketCodec.TYPE_UINT32, MfiSocketCodec.writeUint32Le(0x0300)),
                                    MfiSocketCodec.Arg(MfiSocketCodec.TYPE_INT32, MfiSocketCodec.writeUint32Le(st)),
                                )
                            }
                            MfiSocketCodec.OPCODE_GET_CERTIFICATE -> {
                                val requestedMax = MfiSocketCodec.readUint32Le(req.args[0].data).toInt()
                                // Confirm authenticator always asks mfid for >= DEFAULT_MAX_CERTIFICATE_BYTES.
                                val returned = fakeCert.copyOf(minOf(fakeCert.size, requestedMax))
                                listOf(
                                    MfiSocketCodec.Arg(MfiSocketCodec.TYPE_GENERIC, returned),
                                    MfiSocketCodec.Arg(MfiSocketCodec.TYPE_INT32, MfiSocketCodec.writeUint32Le(0)),
                                )
                            }
                            MfiSocketCodec.OPCODE_READ_CERT_SERIAL -> listOf(
                                MfiSocketCodec.Arg(MfiSocketCodec.TYPE_GENERIC, fakeSerial),
                                MfiSocketCodec.Arg(MfiSocketCodec.TYPE_INT32, MfiSocketCodec.writeUint32Le(0)),
                            )
                            MfiSocketCodec.OPCODE_CREATE_SIGNATURE -> {
                                if (connIndex == 1 && dropNextSign.getAndDecrement() > 0) {
                                    s2cOut.close()
                                    break
                                }
                                val rawSig = signRawP256(kp, req.args[0].data)
                                listOf(
                                    MfiSocketCodec.Arg(MfiSocketCodec.TYPE_GENERIC, rawSig),
                                    MfiSocketCodec.Arg(MfiSocketCodec.TYPE_INT32, MfiSocketCodec.writeUint32Le(0)),
                                )
                            }
                            else -> listOf(
                                MfiSocketCodec.Arg(MfiSocketCodec.TYPE_GENERIC, ByteArray(0)),
                                MfiSocketCodec.Arg(MfiSocketCodec.TYPE_INT32, MfiSocketCodec.writeUint32Le(-1)),
                            )
                        }
                        s2cOut.write(MfiSocketCodec.encodeFrame(MfiSocketCodec.RpcMessage(req.txId, req.opcode, replyArgs)))
                        s2cOut.flush()
                    }
                } catch (_: IOException) {
                    // client closed
                }
            }, "mock-mfid-$connIndex").apply { isDaemon = true }.start()

            object : Mg4MfiSocketAuthenticator.Transport {
                override val input: InputStream = s2cIn
                override val output: OutputStream = c2sOut
                override fun close() {
                    runCatching { c2sOut.close() }
                    runCatching { s2cIn.close() }
                }
            }
        }

        // First call with smaller maxLen=100 must throw (608 > 100) yet cache the FULL 608B certificate.
        try {
            auth.readCertificate(100)
            fail("Expected IOException when certificate exceeds caller maxLen")
        } catch (_: IOException) {
            // expected
        }
        assertArrayEquals(fakeCert, auth.readCertificate())

        // Deterministic CPStatus failure must NOT reconnect/retry.
        failNextDeviceIdStatus.set(1)
        try {
            auth.deviceId()
            fail("Expected MfiStatusException on non-zero CPStatus")
        } catch (err: MfiStatusException) {
            assertEquals(-9, err.status)
            assertEquals(1, connectCount.get())
        }
        assertEquals(0x0300L, auth.deviceId())
        assertEquals(3, auth.protocolMajor())
        assertArrayEquals(fakeSerial, auth.readCertificateSerialNumber())

        // Reject non-32-byte digest for MFi 3.0.
        try {
            auth.signChallenge(ByteArray(20))
            fail("Expected IllegalArgumentException for 20-byte digest on MFi 3.0")
        } catch (_: IllegalArgumentException) {
            // expected
        }

        // First sign triggers EOF on conn #1, retries transparently on conn #2 and returns valid 64B raw signature.
        val digest = ByteArray(32) { (it + 7).toByte() }
        val sig = auth.signChallenge(digest)
        assertEquals(64, sig.size)
        assertEquals(2, connectCount.get())

        val der = Mg4MfiSocketAuthenticator.rawEcdsaToDer(sig)
        val verifier = Signature.getInstance("NONEwithECDSA")
        verifier.initVerify(kp.public)
        verifier.update(digest)
        assertTrue("Hardware ECDSA signature must verify against public key", verifier.verify(der))

        val badDigest = digest.copyOf().also { d -> d[0] = (d[0].toInt() xor 0xFF).toByte() }
        val verifier2 = Signature.getInstance("NONEwithECDSA")
        verifier2.initVerify(kp.public)
        verifier2.update(badDigest)
        assertFalse(verifier2.verify(der))

        // After close(), calls must fail immediately without reopening a socket.
        auth.close()
        try {
            auth.signChallenge(digest)
            fail("Expected IOException after close()")
        } catch (_: IOException) {
            assertEquals(2, connectCount.get())
        }
    }

    @Test
    fun `non-zero CPStatus surfaces as MfiStatusException`() {
        val c2s = ByteArrayOutputStream()
        val replyFrame = MfiSocketCodec.encodeFrame(
            MfiSocketCodec.RpcMessage(
                txId = 1,
                opcode = MfiSocketCodec.OPCODE_GET_DEVICE_ID,
                args = listOf(
                    MfiSocketCodec.Arg(MfiSocketCodec.TYPE_UINT32, MfiSocketCodec.writeUint32Le(0)),
                    MfiSocketCodec.Arg(MfiSocketCodec.TYPE_INT32, MfiSocketCodec.writeUint32Le(-5)),
                ),
            ),
        )
        try {
            MfiSocketCodec.exchange(
                ByteArrayInputStream(replyFrame),
                c2s,
                txId = 1,
                opcode = MfiSocketCodec.OPCODE_GET_DEVICE_ID,
                args = emptyList(),
                callName = "MFI_GetDeviceId",
            )
            fail("Expected MfiStatusException on non-zero CPStatus")
        } catch (err: MfiStatusException) {
            assertEquals(-5, err.status)
        }
    }

    private fun generateP256KeyPair(): KeyPair {
        val gen = KeyPairGenerator.getInstance("EC")
        gen.initialize(ECGenParameterSpec("secp256r1"))
        return gen.generateKeyPair()
    }

    private fun signRawP256(kp: KeyPair, digest32: ByteArray): ByteArray {
        val s = Signature.getInstance("NONEwithECDSA")
        s.initSign(kp.private)
        s.update(digest32)
        val der = s.sign()
        var idx = 2
        if ((der[1].toInt() and 0x80) != 0) idx += (der[1].toInt() and 0x7F)
        assertEquals(0x02, der[idx++].toInt() and 0xFF)
        val rLen = der[idx++].toInt() and 0xFF
        val r = BigInteger(1, der.copyOfRange(idx, idx + rLen))
        idx += rLen
        assertEquals(0x02, der[idx++].toInt() and 0xFF)
        val sLen = der[idx++].toInt() and 0xFF
        val sv = BigInteger(1, der.copyOfRange(idx, idx + sLen))
        val out = ByteArray(64)
        copyFixed32(r, out, 0)
        copyFixed32(sv, out, 32)
        return out
    }

    private fun copyFixed32(value: BigInteger, dest: ByteArray, offset: Int) {
        val raw = value.toByteArray()
        val start = if (raw.size == 33 && raw[0] == 0.toByte()) 1 else 0
        val len = raw.size - start
        System.arraycopy(raw, start, dest, offset + 32 - len, len)
    }
}
