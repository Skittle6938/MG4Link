package com.andrerinas.openheadunit.aap

import com.andrerinas.openheadunit.connection.AccessoryConnection

/**
 * Writes one session's encrypted messages and gives the session up at the first one that is lost.
 *
 * Each message is one TLS record, numbered when it is encrypted. A record that does not leave, or
 * leaves in part, makes every later one unreadable for the phone, so neither carrying on nor
 * sending it again can work: only a new session can.
 *
 * A socket write waits for the phone. A USB write used to give up after 250 ms and the session
 * carried on with the hole, so a phone too busy to read for a moment could fall silent for good.
 *
 * Only used from the send thread.
 *
 * @param endSession called once, with how long to wait before ending the session.
 */
internal class OutboundLink(
    private val connection: AccessoryConnection,
    private val overCable: Boolean,
    private val now: () -> Long,
    private val log: (String) -> Unit,
    private val endSession: (delayMs: Long) -> Unit
) {
    private var broken = false

    /** Returns whether the whole message left. */
    fun write(data: ByteArray, length: Int): Boolean {
        // A socket that fails also fails its reads, which end the session on their own.
        if (broken) return false
        val started = now()
        val written = connection.sendBlocking(data, length, WRITE_TIMEOUT_MS)
        val tookMs = now() - started
        if (overCable && tookMs >= SLOW_WRITE_MS) {
            log("USB write of $length bytes took $tookMs ms (ret=$written)")
        }
        if (written == length) return true

        if (!overCable) {
            log("send failed (ret=$written); the link is already gone")
            return false
        }
        broken = true
        // A write refused at once is usually an unplugged phone: the unplug event follows and ends
        // the session itself, without looking for a phone that is no longer there.
        val delayMs = if (tookMs < UNPLUG_GRACE_MS) UNPLUG_GRACE_MS else 0L
        log("USB send failed (ret=$written of $length, after $tookMs ms): ending the session")
        endSession(delayMs)
        return false
    }

    companion object {
        /** Sockets ignore it: they wait as long as the link lives. */
        const val WRITE_TIMEOUT_MS = 10_000
        const val SLOW_WRITE_MS = 100L
        const val UNPLUG_GRACE_MS = 700L
    }
}
