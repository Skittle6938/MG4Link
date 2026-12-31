/*
 * Derived from shilapi/xcertplay & fatihdonmezdev/DiPlay-MG4 (GPL-3.0).
 * Adapted for MG4Play (AGPL-3.0) with thread-safe concurrent access.
 */
package com.mg4play.carplay.protocol.airplay

import java.util.concurrent.ConcurrentHashMap

/** Thread-safe store of paired CarPlay controllers keyed by their long-term Ed25519 public key. */
class PairingStore(private val onSave: ((String, ByteArray) -> Unit)? = null) {
    private val entries = ConcurrentHashMap<String, ByteArray>()

    fun save(identifier: String, longTermPublicKey: ByteArray) {
        val copy = longTermPublicKey.copyOf()
        entries[identifier] = copy
        onSave?.invoke(identifier, copy.copyOf())
    }

    fun load(identifier: String, longTermPublicKey: ByteArray) {
        entries[identifier] = longTermPublicKey.copyOf()
    }

    fun get(identifier: String): ByteArray? = entries[identifier]?.copyOf()

    fun snapshot(): Map<String, ByteArray> = entries.mapValues { it.value.copyOf() }

    fun clear() = entries.clear()
}
