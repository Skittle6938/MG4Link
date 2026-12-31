/*
 * Derived from shilapi/xcertplay & fatihdonmezdev/DiPlay-MG4 (GPL-3.0).
 * Adapted for MG4Play (AGPL-3.0) with native MG4 MFi 3.0 hardware & SAIC integration.
 */
package com.mg4play.carplay.protocol.airplay

import java.util.UUID

/** Long-term Ed25519 identity of the CarPlay accessory, persisted by the caller. */
data class AirPlayIdentity(
    val privateKey: ByteArray,
    val publicKey: ByteArray,
    val pairingId: String,
) {
    val publicKeyHex: String get() = publicKey.toHexString()

    companion object {
        fun generate(): AirPlayIdentity {
            val keyPair = AirPlayCrypto.ed25519Generate()
            return AirPlayIdentity(keyPair.privateKey, keyPair.publicKey, UUID.randomUUID().toString())
        }
    }
}
