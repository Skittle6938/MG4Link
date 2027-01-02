package com.mg4play.carplay.protocol.transport

import com.mg4play.carplay.protocol.iap2.session.Iap2Session
import com.mg4play.carplay.protocol.iap2.wire.Iap2Frame

internal data class Iap2HandshakeResult(
    val deferredFrames: List<Iap2Frame>,
    val acceptedIdentification: Iap2IdentificationConfig,
)

/**
 * Unified iAP2 Control Session v2 handshake handling Identification (`0x1D00`/`0x1D02`/`0x1D03`)
 * and MFi Authentication (`0xAA00`/`0xAA02`/`0xAA04`/`0xAA05`) in any order or interleaved until
 * both `identified && authenticated`.
 *
 * Non-handshake frames arriving early (e.g. `0x4E09`–`0x4E0D`, `0x5702`, `0x4300` sent once one
 * half finishes) are deferred in order and returned for the control loop to process right after
 * subscriptions are sent.
 */
internal object Iap2Handshake {
    private const val MAX_DEFERRED_FRAMES = 32

    fun perform(
        session: Iap2Session,
        identification: Iap2IdentificationConfig,
        mfi: Iap2MfiAuthenticationClient,
        remainingMillis: () -> Long,
        onProgress: (String) -> Unit,
        onIdentified: () -> Unit = {},
        onAuthenticated: () -> Unit = {},
    ): Iap2HandshakeResult {
        while (true) {
            val readyBudget = remainingMillis()
            if (readyBudget <= 0L) {
                throw Iap2TransportException.TimedOut("Timed out waiting for iAP2 control session readiness")
            }
            if (session.awaitReady(readyBudget)) break
            if (session.isClosed) {
                throw Iap2TransportException.Closed("iAP2 session closed while waiting for readiness")
            }
            if (remainingMillis() <= 0L) {
                throw Iap2TransportException.TimedOut("Timed out waiting for iAP2 control session readiness")
            }
        }

        val identificationExchange = Iap2IdentificationClient(session).newExchange(identification, onProgress)
        val mfiExchange = mfi.newExchange(onProgress)
        val deferred = ArrayList<Iap2Frame>()
        var identified = false
        var authenticated = false

        while (!identified || !authenticated) {
            val recvBudget = remainingMillis()
            if (recvBudget <= 0L) {
                throw Iap2TransportException.TimedOut("Timed out waiting for iAP2 handshake")
            }
            val frame = session.recv(recvBudget)
            if (frame == null) {
                if (session.isClosed) {
                    throw Iap2TransportException.Closed("iAP2 session closed during handshake")
                }
                if (remainingMillis() <= 0L) {
                    throw Iap2TransportException.TimedOut("Timed out waiting for iAP2 handshake")
                }
                continue
            }

            val idOutcome = identificationExchange.handleFrame(frame, remainingMillis)
            if (idOutcome != null) {
                if (idOutcome) {
                    if (!identified) {
                        identified = true
                        onProgress("iap2 identification accepted")
                        onIdentified()
                    }
                }
                continue
            }

            val mfiOutcome = mfiExchange.handleFrame(session, frame, remainingMillis)
            if (mfiOutcome != null) {
                if (mfiOutcome) {
                    if (!authenticated) {
                        authenticated = true
                        onProgress("iap2 authentication accepted")
                        onAuthenticated()
                    }
                }
                continue
            }

            if (deferred.size >= MAX_DEFERRED_FRAMES) {
                throw Iap2IdentificationException.UnexpectedMessage(frame.messageId)
            }
            onProgress("iap2 handshake deferred rx=0x${frame.messageId.toString(16).padStart(4, '0')}")
            deferred.add(frame)
        }

        return Iap2HandshakeResult(deferred, identificationExchange.currentConfig)
    }
}
