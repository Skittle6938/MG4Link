package com.mg4play.carplay.mfi

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.atomic.AtomicInteger

class Mg4MfiSocketAuthenticatorTest {

    @Test
    fun `readCertificate validates X509 DER, retries once on garbage from mfid I2C failure, and caches only valid certs`() {
        val validCertMfi3 = selfSignedEcCertDer(generateP256KeyPair())
        val garbageCert = ByteArray(608) { (it * 31 and 0xFF).toByte() }
        val certCalls = AtomicInteger(0)

        val auth = mockAuthenticator(
            certHandler = {
                if (certCalls.incrementAndGet() == 1) garbageCert else validCertMfi3
            },
            signHandler = { ByteArray(64) { 1 } },
        )
        try {
            val result = auth.readCertificate()
            assertEquals(2, certCalls.get())
            assertArrayEquals(validCertMfi3, result)
            assertEquals(3, auth.protocolMajor())

            // Subsequent call serves the validated cached copy without re-querying mfid.
            assertArrayEquals(validCertMfi3, auth.readCertificate())
            assertEquals(2, certCalls.get())
        } finally {
            auth.close()
        }
    }

    @Test
    fun `readCertificate throws IOException and does not cache when both attempts return invalid DER garbage`() {
        val garbageCert = ByteArray(512) { 0xAB.toByte() }
        val validCertMfi3 = selfSignedEcCertDer(generateP256KeyPair())
        val certCalls = AtomicInteger(0)

        val auth = mockAuthenticator(
            certHandler = {
                val call = certCalls.incrementAndGet()
                if (call <= 2) garbageCert else validCertMfi3
            },
            signHandler = { ByteArray(64) { 1 } },
        )
        try {
            try {
                auth.readCertificate()
                fail("Expected IOException when both certificate reads return invalid X.509 garbage")
            } catch (err: IOException) {
                assertEquals(2, certCalls.get())
                assertTrue(err.message.orEmpty().contains("X.509"))
            }

            // Because garbage was never cached, a later call succeeds once I2C recovers.
            assertArrayEquals(validCertMfi3, auth.readCertificate())
            assertEquals(3, certCalls.get())
        } finally {
            auth.close()
        }
    }

    @Test
    fun `signChallenge retries once on 256-byte garbage from mfid I2C failure and succeeds on valid 64-byte MFi 3_0 signature`() {
        val validCertMfi3 = selfSignedEcCertDer(generateP256KeyPair())
        val validSig64 = ByteArray(64) { (it + 1).toByte() }
        val garbageSig256 = ByteArray(256) { 0xA5.toByte() }
        val signCalls = AtomicInteger(0)

        val auth = mockAuthenticator(
            certHandler = { validCertMfi3 },
            signHandler = {
                if (signCalls.incrementAndGet() == 1) garbageSig256 else validSig64
            },
        )
        try {
            val digest = ByteArray(32) { it.toByte() }
            val result = auth.signChallenge(digest)
            assertEquals(2, signCalls.get())
            assertArrayEquals(validSig64, result)
        } finally {
            auth.close()
        }
    }

    @Test
    fun `signChallenge throws IOException when both attempts return 256-byte garbage`() {
        val validCertMfi3 = selfSignedEcCertDer(generateP256KeyPair())
        val garbageSig256 = ByteArray(256) { 0x5A.toByte() }
        val signCalls = AtomicInteger(0)

        val auth = mockAuthenticator(
            certHandler = { validCertMfi3 },
            signHandler = {
                signCalls.incrementAndGet()
                garbageSig256
            },
        )
        try {
            val digest = ByteArray(32) { it.toByte() }
            try {
                auth.signChallenge(digest)
                fail("Expected IOException when signature remains 256 bytes after retry")
            } catch (err: IOException) {
                assertEquals(2, signCalls.get())
                assertTrue(err.message.orEmpty().contains("256"))
                assertTrue(err.message.orEmpty().contains("64"))
            }
        } finally {
            auth.close()
        }
    }

    @Test
    fun `signChallenge validates 128-byte signature for MFi 2_0C and retries on 256-byte garbage`() {
        val validCertMfi2 = selfSignedRsaCertDer(generateRsa1024KeyPair())
        val validSig128 = ByteArray(128) { (it + 3).toByte() }
        val garbageSig256 = ByteArray(256) { 0xEE.toByte() }
        val signCalls = AtomicInteger(0)

        val auth = mockAuthenticator(
            certHandler = { validCertMfi2 },
            signHandler = {
                if (signCalls.incrementAndGet() == 1) garbageSig256 else validSig128
            },
        )
        try {
            assertEquals(2, auth.protocolMajor())
            assertEquals(128, Mg4MfiSocketAuthenticator.expectedSignatureLength(2))
            assertEquals(64, Mg4MfiSocketAuthenticator.expectedSignatureLength(3))

            val sha1Digest = ByteArray(20) { (it + 5).toByte() }
            val result = auth.signChallenge(sha1Digest)
            assertEquals(2, signCalls.get())
            assertArrayEquals(validSig128, result)
        } finally {
            auth.close()
        }
    }

    private fun mockAuthenticator(
        certHandler: () -> ByteArray,
        signHandler: (ByteArray) -> ByteArray,
    ): Mg4MfiSocketAuthenticator = Mg4MfiSocketAuthenticator {
        val c2sIn = PipedInputStream(8192)
        val c2sOut = PipedOutputStream(c2sIn)
        val s2cIn = PipedInputStream(8192)
        val s2cOut = PipedOutputStream(s2cIn)

        Thread({
            try {
                while (true) {
                    val req = MfiSocketCodec.readFrame(c2sIn)
                    val replyArgs = when (req.opcode) {
                        MfiSocketCodec.OPCODE_GET_CERTIFICATE -> listOf(
                            MfiSocketCodec.Arg(MfiSocketCodec.TYPE_GENERIC, certHandler()),
                            MfiSocketCodec.Arg(MfiSocketCodec.TYPE_INT32, MfiSocketCodec.writeUint32Le(0)),
                        )
                        MfiSocketCodec.OPCODE_CREATE_SIGNATURE -> listOf(
                            MfiSocketCodec.Arg(MfiSocketCodec.TYPE_GENERIC, signHandler(req.args[0].data)),
                            MfiSocketCodec.Arg(MfiSocketCodec.TYPE_INT32, MfiSocketCodec.writeUint32Le(0)),
                        )
                        else -> listOf(
                            MfiSocketCodec.Arg(MfiSocketCodec.TYPE_UINT32, MfiSocketCodec.writeUint32Le(0x0300)),
                            MfiSocketCodec.Arg(MfiSocketCodec.TYPE_INT32, MfiSocketCodec.writeUint32Le(0)),
                        )
                    }
                    s2cOut.write(MfiSocketCodec.encodeFrame(MfiSocketCodec.RpcMessage(req.txId, req.opcode, replyArgs)))
                    s2cOut.flush()
                }
            } catch (_: IOException) {
                // client closed
            }
        }, "mock-mfid-sig-test").apply { isDaemon = true }.start()

        object : Mg4MfiSocketAuthenticator.Transport {
            override val input: InputStream = s2cIn
            override val output: OutputStream = c2sOut
            override fun close() {
                runCatching { c2sOut.close() }
                runCatching { s2cIn.close() }
            }
        }
    }

    internal companion object {
        fun generateP256KeyPair(): KeyPair {
            val gen = KeyPairGenerator.getInstance("EC")
            gen.initialize(ECGenParameterSpec("secp256r1"))
            return gen.generateKeyPair()
        }

        fun generateRsa1024KeyPair(): KeyPair {
            val gen = KeyPairGenerator.getInstance("RSA")
            gen.initialize(1024)
            return gen.generateKeyPair()
        }

        /** Builds a minimal valid DER-encoded self-signed X.509 ECDSA P-256 certificate. */
        fun selfSignedEcCertDer(kp: KeyPair): ByteArray {
            // OID 1.2.840.10045.4.3.2 (ecdsa-with-SHA256)
            val algId = derTlv(
                0x30,
                derTlv(0x06, byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02)),
            )
            return buildSelfSignedCert(kp, algId, "SHA256withECDSA")
        }

        /** Builds a minimal valid DER-encoded self-signed X.509 RSA certificate. */
        fun selfSignedRsaCertDer(kp: KeyPair): ByteArray {
            // OID 1.2.840.113549.1.1.11 (sha256WithRSAEncryption) + NULL
            val algId = derTlv(
                0x30,
                derTlv(
                    0x06,
                    byteArrayOf(
                        0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x0B,
                    ),
                ) + byteArrayOf(0x05, 0x00),
            )
            return buildSelfSignedCert(kp, algId, "SHA256withRSA")
        }

        private fun buildSelfSignedCert(kp: KeyPair, algId: ByteArray, jcaSigAlg: String): ByteArray {
            val serial = derTlv(0x02, byteArrayOf(0x01))
            val cnOid = derTlv(0x06, byteArrayOf(0x55, 0x04, 0x03)) // 2.5.4.3 commonName
            val cnVal = derTlv(0x0C, "MG4Test".toByteArray(Charsets.UTF_8))
            val name = derTlv(0x30, derTlv(0x31, derTlv(0x30, cnOid + cnVal)))
            val validity = derTlv(
                0x30,
                derTlv(0x17, "240101000000Z".toByteArray(Charsets.US_ASCII)) +
                    derTlv(0x17, "350101000000Z".toByteArray(Charsets.US_ASCII)),
            )
            val tbs = derTlv(0x30, serial + algId + name + validity + name + kp.public.encoded)
            val sig = Signature.getInstance(jcaSigAlg).apply {
                initSign(kp.private)
                update(tbs)
            }.sign()
            val bitString = derTlv(0x03, byteArrayOf(0x00) + sig)
            return derTlv(0x30, tbs + algId + bitString)
        }

        private fun derLength(len: Int): ByteArray = when {
            len < 0x80 -> byteArrayOf(len.toByte())
            len <= 0xff -> byteArrayOf(0x81.toByte(), len.toByte())
            else -> byteArrayOf(0x82.toByte(), (len ushr 8).toByte(), len.toByte())
        }

        private fun derTlv(tag: Int, content: ByteArray): ByteArray {
            val lenBytes = derLength(content.size)
            val out = ByteArray(1 + lenBytes.size + content.size)
            out[0] = tag.toByte()
            System.arraycopy(lenBytes, 0, out, 1, lenBytes.size)
            System.arraycopy(content, 0, out, 1 + lenBytes.size, content.size)
            return out
        }
    }
}
