package com.mg4play.carplay.mfi

/**
 * Common Apple MFi authentication contract implemented by MG4's hardware coprocessor daemon
 * (`/dev/socket/MFISocket`) and test doubles.
 *
 * Intentionally matches the `MfiAuthenticator` shape expected by iAP2 and AirPlay `/auth-setup`
 * (MFi-SAP) so Phase 3's CarPlay protocol engine plugs directly into MG4's genuine MFi 3.0 chip
 * with zero third-party or leaked keys.
 */
interface MfiAuthenticator {

    /** MFi protocol major version (`3` for MFi 3.0 EC P-256 / SHA-256, `2` for MFi 2.0C RSA / SHA-1). */
    fun protocolMajor(): Int

    /** Reads the DER-encoded X.509 Apple accessory certificate from the coprocessor. */
    fun readCertificate(maximumOutputLength: Int = DEFAULT_MAX_CERTIFICATE_BYTES): ByteArray

    /**
     * Signs a pre-hashed digest (32-byte SHA-256 for MFi 3.0, 20-byte SHA-1 for MFi 2.0C) and
     * returns the raw coprocessor signature (64-byte raw `r || s` for MFi 3.0 ECDSA P-256).
     */
    fun signChallenge(challenge: ByteArray): ByteArray

    /** Reads the 32-bit coprocessor device ID (`0x00000300` on MG4's MFi 3.0 chip). */
    fun deviceId(): Long

    /** Reads the accessory certificate serial number bytes from the coprocessor. */
    fun readCertificateSerialNumber(): ByteArray

    companion object {
        const val DEFAULT_MAX_CERTIFICATE_BYTES = 2048
    }
}

/** Diagnostic outcome of [Mg4MfiSocketAuthenticator.selfCheck]. */
data class MfiSelfCheckResult(
    val ok: Boolean,
    val deviceId: Long = 0L,
    val protocolMajor: Int = 0,
    val certificateBytes: Int = 0,
    val signatureBytes: Int = 0,
    val signLatencyMs: Long = 0L,
    val chipDescription: String = "",
    val error: String? = null,
)
