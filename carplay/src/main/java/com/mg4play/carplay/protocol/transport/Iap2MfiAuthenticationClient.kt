/*
 * Derived from shilapi/xcertplay & fatihdonmezdev/DiPlay-MG4 (GPL-3.0).
 * Adapted for MG4Play (AGPL-3.0) to authenticate strictly via MG4's native MFi hardware socket.
 */
package com.mg4play.carplay.protocol.transport

import com.mg4play.carplay.mfi.MfiAuthenticator
import com.mg4play.carplay.protocol.iap2.message.Iap2AuthenticationMessages
import com.mg4play.carplay.protocol.iap2.session.Iap2Session
import com.mg4play.carplay.protocol.iap2.wire.Iap2Frame

/** Runs the iAP2 CSM MFi authentication exchange (`0xAA00`–`0xAA05`) without taking ownership of [Iap2Session]. */
class Iap2MfiAuthenticationClient(
    private val authentication: MfiAuthenticator,
    private val maximumCertificateLength: Int = MfiAuthenticator.DEFAULT_MAX_CERTIFICATE_BYTES,
) {
    init {
        require(maximumCertificateLength in 1..MAX_CSM_CERTIFICATE_BYTES) {
            "maximumCertificateLength must be in 1..$MAX_CSM_CERTIFICATE_BYTES"
        }
    }

    /** Blocks until the phone confirms `0xAA05`, or throws [Iap2MfiAuthenticationException]. */
    fun run(
        session: Iap2Session,
        timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
        onProgress: (String) -> Unit = {},
    ) {
        require(timeoutMillis in 1..MAX_TIMEOUT_MILLIS) {
            "timeoutMillis must be in 1..$MAX_TIMEOUT_MILLIS"
        }
        val deadlineNanos = deadlineAfter(timeoutMillis)
        val exchange = newExchange(onProgress).also { it.preloadCertificate() }
        while (true) {
            val remaining = remainingMillis(deadlineNanos)
            if (remaining == 0L) throw Iap2MfiAuthenticationException("Timed out waiting for iAP2 MFi authentication")
            val frame = session.recv(remaining)
                ?: throw Iap2MfiAuthenticationException("Timed out waiting for iAP2 MFi authentication")
            val handled = exchange.handleFrame(session, frame) { remainingMillis(deadlineNanos) }
                ?: throw Iap2MfiAuthenticationException(
                    "Unexpected iAP2 MFi message 0x${frame.messageId.toString(16).padStart(4, '0')}",
                )
            if (handled) return
        }
    }

    /** Creates a stateful per-session MFi exchange usable inside a unified iAP2 handshake loop. */
    internal fun newExchange(onProgress: (String) -> Unit = {}): Exchange = Exchange(onProgress)

    internal inner class Exchange(
        private val onProgress: (String) -> Unit,
    ) {
        private var cachedCertificateFrame: Iap2Frame? = null

        fun preloadCertificate(): Iap2Frame = certificateFrame()

        /**
         * Handles a single MFi authentication frame (`0xAA00`/`0xAA02`/`0xAA04`/`0xAA05`).
         *
         * Returns `true` when `0xAA05` succeeded, `false` when `0xAA00`/`0xAA02` was answered,
         * or `null` when [frame] is not an MFi authentication message.
         */
        fun handleFrame(
            session: Iap2Session,
            frame: Iap2Frame,
            remainingMillis: () -> Long,
        ): Boolean? = when (frame.messageId) {
            REQUEST_CERTIFICATE -> {
                onProgress("iap2 mfi rx=0xaa00 request-certificate")
                val certificateFrame = certificateFrame()
                sendWithBudget(session, certificateFrame, remainingMillis)
                onProgress("iap2 mfi tx=0xaa01 certificate bytes=${certificateFrame.payload.size}")
                false
            }
            REQUEST_CHALLENGE -> {
                val challenge = requireParameterZero(frame)
                if (challenge.size !in 1..MAXIMUM_CHALLENGE_BYTES) {
                    throw Iap2MfiAuthenticationException("Invalid iAP2 MFi challenge length ${challenge.size}")
                }
                onProgress("iap2 mfi rx=0xaa02 challenge bytes=${challenge.size}")
                val signature = authentication.signChallenge(challenge)
                sendWithBudget(session, Iap2AuthenticationMessages.response(signature), remainingMillis)
                onProgress("iap2 mfi tx=0xaa03 signature bytes=${signature.size}")
                false
            }
            AUTHENTICATION_SUCCEEDED -> {
                onProgress("iap2 mfi rx=0xaa05 authentication-succeeded")
                true
            }
            AUTHENTICATION_FAILED -> throw Iap2MfiAuthenticationException("iPhone sent AuthenticationFailed")
            else -> null
        }

        private fun certificateFrame(): Iap2Frame = cachedCertificateFrame ?: run {
            val certificate = authentication.readCertificate(maximumCertificateLength)
            val frame = Iap2AuthenticationMessages.accessoryCertificate(certificate)
            onProgress(
                "mfi protocol=${authentication.protocolMajor()} " +
                    "certificate loaded bytes=${certificate.size} " +
                    "payload bytes=${frame.payload.size}",
            )
            cachedCertificateFrame = frame
            frame
        }
    }

    private fun sendWithBudget(
        session: Iap2Session,
        frame: Iap2Frame,
        remainingMillis: () -> Long,
    ) {
        val remaining = remainingMillis()
        if (remaining <= 0L) throw Iap2MfiAuthenticationException("Timed out sending iAP2 MFi authentication reply")
        session.send(frame, remaining)
    }

    private fun requireParameterZero(frame: Iap2Frame): ByteArray {
        return try {
            Iap2AuthenticationMessages.challenge(frame)
        } catch (failure: Exception) {
            throw Iap2MfiAuthenticationException("iAP2 MFi challenge is missing parameter 0", failure)
        }
    }

    private fun deadlineAfter(timeoutMillis: Long): Long {
        val now = System.nanoTime()
        val delta = timeoutMillis * NANOS_PER_MILLISECOND
        return if (Long.MAX_VALUE - now < delta) Long.MAX_VALUE else now + delta
    }

    private fun remainingMillis(deadlineNanos: Long): Long {
        val remaining = deadlineNanos - System.nanoTime()
        if (remaining <= 0) return 0
        return ((remaining + NANOS_PER_MILLISECOND - 1) / NANOS_PER_MILLISECOND)
            .coerceAtMost(MAX_TIMEOUT_MILLIS)
    }

    companion object {
        private const val REQUEST_CERTIFICATE = 0xaa00
        private const val REQUEST_CHALLENGE = 0xaa02
        private const val AUTHENTICATION_FAILED = 0xaa04
        private const val AUTHENTICATION_SUCCEEDED = 0xaa05
        private const val MAXIMUM_CHALLENGE_BYTES = 128
        private const val MAX_CSM_CERTIFICATE_BYTES = 65_525
        private const val DEFAULT_TIMEOUT_MILLIS = 30_000L
        private const val MAX_TIMEOUT_MILLIS = 5 * 60 * 1_000L
        private const val NANOS_PER_MILLISECOND = 1_000_000L
    }
}

/** A malformed, rejected, unexpected, or timed-out iAP2 MFi authentication exchange. */
class Iap2MfiAuthenticationException(message: String, cause: Throwable? = null) :
    Iap2TransportException(message, cause)
