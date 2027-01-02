package com.mg4play.carplay.mfi

import android.net.LocalSocket
import android.net.LocalSocketAddress
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPublicKey
import java.util.concurrent.TimeUnit

/**
 * Hardware Apple MFi 3.0 / 2.0 authenticator backed directly by MG4's `/dev/socket/MFISocket`.
 *
 * Blocking I/O: call off the main thread. All RPC calls are serialized because `/system/bin/mfid`
 * drives a single I2C coprocessor at `/dev/i2c-3` (addr `0x10`). [close] shuts down the underlying
 * socket immediately without acquiring [lock] so main-thread teardown can unblock in-flight reads
 * without ANR.
 */
class Mg4MfiSocketAuthenticator(
    private val transportFactory: () -> Transport = ::openAndroidLocalSocket,
) : MfiAuthenticator, Closeable {

    interface Transport : Closeable {
        val input: InputStream
        val output: OutputStream
    }

    private val lock = Any()

    @Volatile
    private var closed = false

    @Volatile
    private var transport: Transport? = null

    private var nextTxId = 1
    private var cachedDeviceId: Long? = null
    private var cachedCertificate: ByteArray? = null
    private var cachedProtocolMajor: Int? = null
    private var cachedCertSerial: ByteArray? = null

    override fun deviceId(): Long = synchronized(lock) {
        ensureOpen()
        cachedDeviceId?.let { return it }
        val raw = performRpc(
            opcode = MfiSocketCodec.OPCODE_GET_DEVICE_ID,
            args = emptyList(),
            callName = "MFI_GetDeviceId",
        )
        val id = MfiSocketCodec.readUint32Le(raw)
        cachedDeviceId = id
        id
    }

    override fun protocolMajor(): Int = synchronized(lock) {
        ensureOpen()
        cachedProtocolMajor?.let { return it }
        val cert = readCertificateLocked(MfiAuthenticator.DEFAULT_MAX_CERTIFICATE_BYTES)
        val major = inferProtocolMajor(cert)
        cachedProtocolMajor = major
        major
    }

    override fun readCertificate(maximumOutputLength: Int): ByteArray = synchronized(lock) {
        ensureOpen()
        require(maximumOutputLength in 1..MfiSocketCodec.MAX_FRAME_BYTES) {
            "maximumOutputLength must be in 1..${MfiSocketCodec.MAX_FRAME_BYTES}"
        }
        readCertificateLocked(maximumOutputLength).copyOf()
    }

    override fun signChallenge(challenge: ByteArray): ByteArray = synchronized(lock) {
        ensureOpen()
        require(challenge.size in MIN_CHALLENGE_BYTES..MAX_CHALLENGE_BYTES) {
            "Challenge must be $MIN_CHALLENGE_BYTES..$MAX_CHALLENGE_BYTES bytes (got ${challenge.size})"
        }
        val expectedMajor = cachedProtocolMajor ?: inferProtocolMajor(
            readCertificateLocked(MfiAuthenticator.DEFAULT_MAX_CERTIFICATE_BYTES),
        ).also { cachedProtocolMajor = it }
        if (expectedMajor == 3 && challenge.size != 32) {
            throw IllegalArgumentException("MFi 3.0 expects a 32-byte SHA-256 digest (got ${challenge.size})")
        }
        val expectedSignatureBytes = expectedSignatureLength(expectedMajor)
        val args = listOf(MfiSocketCodec.Arg(MfiSocketCodec.TYPE_GENERIC, challenge))
        var lastInvalidSize = -1
        for (attempt in 0..1) {
            val signature = performRpc(
                opcode = MfiSocketCodec.OPCODE_CREATE_SIGNATURE,
                args = args,
                callName = "MFI_CreateSignature",
            )
            if (signature.size == expectedSignatureBytes) {
                return signature
            }
            // Stock /system/bin/mfid ignores I2C failures in MFI_CreateSignature and returns
            // CPStatus=0 with a 256-byte uninitialized stack buffer; reject and retry once.
            lastInvalidSize = signature.size
        }
        throw IOException(
            "MFI_CreateSignature returned invalid signature length $lastInvalidSize " +
                "(expected $expectedSignatureBytes for MFi $expectedMajor.0)",
        )
    }

    override fun readCertificateSerialNumber(): ByteArray = synchronized(lock) {
        ensureOpen()
        cachedCertSerial?.let { return it.copyOf() }
        val serial = performRpc(
            opcode = MfiSocketCodec.OPCODE_READ_CERT_SERIAL,
            args = emptyList(),
            callName = "MFI_ReadCertificateSerialNum",
        )
        cachedCertSerial = serial
        serial.copyOf()
    }

    /**
     * End-to-end hardware check: reads device ID and certificate, signs a fresh random digest
     * on the MFi chip, and verifies the signature locally against the certificate's public key.
     * Never reads or exposes certificate serial numbers.
     */
    fun selfCheck(): MfiSelfCheckResult = try {
        val devId = deviceId()
        val certBytes = readCertificate()
        val cert = parseX509(certBytes)
        val major = inferProtocolMajor(certBytes, cert)
        val digestSize = if (major == 2) 20 else 32
        val digest = ByteArray(digestSize).also { SecureRandom().nextBytes(it) }

        val startNs = System.nanoTime()
        val sig = signChallenge(digest)
        val latencyMs = TimeUnit.NANOSECONDS.toMillis((System.nanoTime() - startNs).coerceAtLeast(0L))

        val verified = verifySignature(cert, digest, sig)
        val desc = when (val pk = cert.publicKey) {
            is ECPublicKey -> "MFi 3.0 (EC ${pk.params.order.bitLength()}-bit)"
            is RSAPublicKey -> "MFi 2.0 (RSA ${pk.modulus.bitLength()}-bit)"
            else -> "MFi $major (${pk.algorithm})"
        }
        if (!verified) {
            MfiSelfCheckResult(
                ok = false,
                deviceId = devId,
                protocolMajor = major,
                certificateBytes = certBytes.size,
                signatureBytes = sig.size,
                signLatencyMs = latencyMs,
                chipDescription = desc,
                error = "Hardware signature verification failed",
            )
        } else {
            MfiSelfCheckResult(
                ok = true,
                deviceId = devId,
                protocolMajor = major,
                certificateBytes = certBytes.size,
                signatureBytes = sig.size,
                signLatencyMs = latencyMs,
                chipDescription = desc,
            )
        }
    } catch (e: Exception) {
        MfiSelfCheckResult(
            ok = false,
            error = "${e.javaClass.simpleName}: ${e.message ?: "unknown"}",
        )
    }

    /** Non-blocking close: marks closed and closes any active socket immediately to unblock reads. */
    override fun close() {
        closed = true
        val current = transport
        transport = null
        runCatching { current?.close() }
    }

    private fun ensureOpen() {
        if (closed) throw IOException("Mg4MfiSocketAuthenticator is closed")
    }

    private fun readCertificateLocked(maxLen: Int): ByteArray {
        val cert = cachedCertificate ?: run {
            // Always fetch the full certificate from mfid so a small caller maxLen never caches a truncated copy.
            val fetchMax = maxOf(maxLen, MfiAuthenticator.DEFAULT_MAX_CERTIFICATE_BYTES)
                .coerceAtMost(MfiSocketCodec.MAX_FRAME_BYTES)
            val args = listOf(MfiSocketCodec.Arg(MfiSocketCodec.TYPE_UINT32, MfiSocketCodec.writeUint32Le(fetchMax)))
            var lastError: IOException? = null
            var validCert: ByteArray? = null
            var parsedCert: X509Certificate? = null
            for (attempt in 0..1) {
                val fetched = performRpc(
                    opcode = MfiSocketCodec.OPCODE_GET_CERTIFICATE,
                    args = args,
                    callName = "MFI_GetCertificate",
                )
                if (fetched.isEmpty() || fetched.size > fetchMax) {
                    lastError = IOException("Unexpected MFi certificate length: ${fetched.size}")
                    continue
                }
                val parsed = try {
                    parseX509(fetched)
                } catch (err: Exception) {
                    // Stock /system/bin/mfid ignores I2C failures in MFI_GetCertificate and returns
                    // CPStatus=0 with uninitialized buffer garbage; reject and retry once before failing.
                    lastError = IOException(
                        "MFI_GetCertificate returned invalid X.509 certificate (${fetched.size}B)",
                        err,
                    )
                    continue
                }
                validCert = fetched
                parsedCert = parsed
                break
            }
            val accepted = validCert
                ?: throw (lastError ?: IOException("MFI_GetCertificate returned invalid certificate"))
            cachedCertificate = accepted
            if (cachedProtocolMajor == null) {
                cachedProtocolMajor = inferProtocolMajor(accepted, parsedCert)
            }
            accepted
        }
        if (cert.size > maxLen) {
            throw IOException("MFi certificate (${cert.size}B) exceeds requested limit ($maxLen)")
        }
        return cert
    }

    private fun performRpc(opcode: Int, args: List<MfiSocketCodec.Arg>, callName: String): ByteArray {
        var lastError: IOException? = null
        // Retry once on transport/EOF failure in case mfid closed an idle socket; never retry CPStatus errors.
        for (attempt in 0..1) {
            ensureOpen()
            val conn = ensureTransportLocked()
            try {
                val txId = nextTxId++
                return MfiSocketCodec.exchange(conn.input, conn.output, txId, opcode, args, callName)
            } catch (statusError: MfiStatusException) {
                throw statusError
            } catch (io: IOException) {
                lastError = io
                closeTransportLocked(conn)
                if (closed || attempt == 1) break
            }
        }
        throw lastError ?: IOException("$callName failed")
    }

    private fun ensureTransportLocked(): Transport {
        ensureOpen()
        transport?.let { return it }
        val opened = transportFactory()
        if (closed) {
            runCatching { opened.close() }
            throw IOException("Mg4MfiSocketAuthenticator closed during connect")
        }
        transport = opened
        return opened
    }

    private fun closeTransportLocked(target: Transport) {
        if (transport === target) transport = null
        runCatching { target.close() }
    }

    companion object {
        private const val SOCKET_TIMEOUT_MS = 5_000
        private const val MIN_CHALLENGE_BYTES = 16
        private const val MAX_CHALLENGE_BYTES = 128
        private const val MFI3_MAX_CERT_BYTES = 640
        internal const val MFI3_SIGNATURE_BYTES = 64
        internal const val MFI2_SIGNATURE_BYTES = 128

        internal fun expectedSignatureLength(protocolMajor: Int): Int =
            if (protocolMajor == 3) MFI3_SIGNATURE_BYTES else MFI2_SIGNATURE_BYTES

        private fun openAndroidLocalSocket(): Transport {
            val socket = LocalSocket(LocalSocket.SOCKET_STREAM)
            try {
                socket.connect(
                    LocalSocketAddress(
                        MfiSocketCodec.SOCKET_PATH,
                        LocalSocketAddress.Namespace.FILESYSTEM,
                    ),
                )
                socket.soTimeout = SOCKET_TIMEOUT_MS
            } catch (io: IOException) {
                runCatching { socket.close() }
                throw io
            }
            return object : Transport {
                override val input: InputStream = socket.inputStream
                override val output: OutputStream = socket.outputStream
                override fun close() {
                    // Shutdown both directions first so Android Linux AF_UNIX unblocks any
                    // concurrent blocking read() immediately instead of waiting for soTimeout.
                    runCatching { socket.shutdownInput() }
                    runCatching { socket.shutdownOutput() }
                    socket.close()
                }
            }
        }

        internal fun parseX509(certBytes: ByteArray): X509Certificate {
            val factory = CertificateFactory.getInstance("X.509")
            return factory.generateCertificate(ByteArrayInputStream(certBytes)) as X509Certificate
        }

        internal fun inferProtocolMajor(
            certBytes: ByteArray,
            parsed: X509Certificate? = runCatching { parseX509(certBytes) }.getOrNull(),
        ): Int = when {
            parsed?.publicKey is ECPublicKey -> 3
            parsed?.publicKey is RSAPublicKey -> 2
            certBytes.size <= MFI3_MAX_CERT_BYTES -> 3
            else -> 2
        }

        internal fun verifySignature(cert: X509Certificate, digest: ByteArray, rawSignature: ByteArray): Boolean {
            return when (cert.publicKey) {
                is ECPublicKey -> {
                    if (rawSignature.size != 64) return false
                    val derSig = rawEcdsaToDer(rawSignature)
                    val verifier = Signature.getInstance("NONEwithECDSA")
                    verifier.initVerify(cert.publicKey)
                    verifier.update(digest)
                    verifier.verify(derSig)
                }
                is RSAPublicKey -> {
                    val verifier = Signature.getInstance("NONEwithRSA")
                    verifier.initVerify(cert.publicKey)
                    verifier.update(digest)
                    verifier.verify(rawSignature)
                }
                else -> false
            }
        }

        /** Converts a 64-byte raw IEEE P1363 `(r || s)` P-256 signature to ASN.1 DER for JCA verification. */
        internal fun rawEcdsaToDer(raw64: ByteArray): ByteArray {
            require(raw64.size == 64) { "Expected 64-byte raw P-256 signature, got ${raw64.size}" }
            val r = BigInteger(1, raw64.copyOfRange(0, 32)).toByteArray()
            val s = BigInteger(1, raw64.copyOfRange(32, 64)).toByteArray()
            val seqLen = 2 + r.size + 2 + s.size
            val out = ByteArrayOutputStream(2 + seqLen)
            out.write(0x30)
            out.write(seqLen)
            out.write(0x02)
            out.write(r.size)
            out.write(r)
            out.write(0x02)
            out.write(s.size)
            out.write(s)
            return out.toByteArray()
        }
    }
}
