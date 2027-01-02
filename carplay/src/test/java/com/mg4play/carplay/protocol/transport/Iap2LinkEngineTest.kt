package com.mg4play.carplay.protocol.transport

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Iap2LinkEngineTest {

    @Test
    fun pureAckPackets_doNotIncrementAccumulatedAcknowledgementsOrPingPong() {
        val engine = negotiatedEngine(
            peerSync = peerSync(maxOutgoing = 4, maxAcknowledgements = 2, maxRetransmissions = 4),
        )

        // Feed 10 consecutive pure ACK frames (payload = null). None should trigger an unsolicited ACK.
        repeat(10) { idx ->
            val pureAck = buildFrame(
                control = 0x40,
                sequence = 10,
                ack = 99,
                sessionId = 0,
                payload = null,
            )
            engine.feed(pureAck, nowMillis = 20L + idx * 10L)
            assertEquals(
                "Pure ACK #$idx must not trigger unsolicited ACK ping-pong",
                0,
                engine.takeOutput().size,
            )
        }
        assertEquals(Iap2LinkEngine.State.NORMAL, engine.state())
    }

    @Test
    fun retransmitAndAckDeadlines_useMinOfExistingDeadlineInsteadOfOverwriting() {
        val engine = negotiatedEngine(
            peerSync = peerSync(
                maxOutgoing = 4,
                retransmissionTimeoutMillis = 4_000,
                acknowledgementTimeoutMillis = 500,
                maxRetransmissions = 4,
                maxAcknowledgements = 4,
            ),
        )

        // Packet 1 sent at t=100 (retransmit deadline 4100); packet 2 sent at t=2000 (deadline 6000).
        engine.sendControl(byteArrayOf(1, 2, 3), nowMillis = 100L)
        engine.sendControl(byteArrayOf(4, 5, 6), nowMillis = 2_000L)
        engine.takeOutput()
        assertEquals(4_100L, engine.nextDeadlineMillis())

        // Incoming data packet 1 at t=2100 sets ack deadline 2600; packet 2 at t=2400 must keep 2600.
        engine.feed(
            buildFrame(control = 0x40, sequence = 11, ack = 99, sessionId = 10, payload = byteArrayOf(0x11)),
            nowMillis = 2_100L,
        )
        assertEquals(2_600L, engine.nextDeadlineMillis())
        engine.feed(
            buildFrame(control = 0x40, sequence = 12, ack = 99, sessionId = 10, payload = byteArrayOf(0x22)),
            nowMillis = 2_400L,
        )
        assertEquals(
            "Second incoming data packet must not push earlier ACK deadline forward",
            2_600L,
            engine.nextDeadlineMillis(),
        )
    }

    @Test
    fun maxRetransmissions_sendsFinalRetryBeforeDying() {
        val engine = negotiatedEngine(
            peerSync = peerSync(
                maxOutgoing = 4,
                retransmissionTimeoutMillis = 1_000,
                acknowledgementTimeoutMillis = 500,
                maxRetransmissions = 1,
                maxAcknowledgements = 3,
            ),
        )

        engine.sendControl(byteArrayOf(0x40, 0x40, 0x00, 0x06, 0x1d, 0x01), nowMillis = 100L)
        val initialOut = engine.takeOutput()
        assertTrue(initialOut.isNotEmpty())

        // First timeout at t=1100: retransmissions becomes 1 == maxRetransmissions (1) -> MUST send retry #1!
        engine.advanceTime(1_100L)
        assertEquals(Iap2LinkEngine.State.NORMAL, engine.state())
        val retryOut = engine.takeOutput()
        assertTrue("Expected retransmission #1 before dying", retryOut.isNotEmpty())
        assertArrayEquals(initialOut, retryOut)

        // Second timeout at t=2100: retransmissions becomes 2 > maxRetransmissions (1) -> NOW die.
        engine.advanceTime(2_100L)
        assertEquals(Iap2LinkEngine.State.DEAD, engine.state())
    }

    @Test
    fun maxOutgoing_enforcesExactWindowAndRejectsZeroMaxOutgoing() {
        val engine = negotiatedEngine(
            peerSync = peerSync(
                maxOutgoing = 2,
                retransmissionTimeoutMillis = 4_000,
                acknowledgementTimeoutMillis = 500,
                maxRetransmissions = 4,
                maxAcknowledgements = 3,
            ),
        )

        engine.sendControl(byteArrayOf(1), nowMillis = 100L)
        assertTrue(engine.takeOutput().isNotEmpty())
        assertTrue(engine.writable())

        engine.sendControl(byteArrayOf(2), nowMillis = 100L)
        assertTrue(engine.takeOutput().isNotEmpty())
        assertTrue(engine.writable())

        // 3rd packet exceeds maxOutgoing=2 -> must queue, NOT transmit 3 packets in flight.
        engine.sendControl(byteArrayOf(3), nowMillis = 100L)
        assertEquals("3rd packet must wait in queue when 2 are already in flight", 0, engine.takeOutput().size)
        assertFalse(engine.writable())

        // Peer acknowledges packet #1 (seq=100) -> 3rd packet transmits immediately.
        engine.feed(
            buildFrame(control = 0x40, sequence = 10, ack = 100, sessionId = 0, payload = null),
            nowMillis = 150L,
        )
        assertTrue(engine.takeOutput().isNotEmpty())
        assertTrue(engine.writable())

        // Peer advertising maxOutgoing=0 must be rejected as unusable.
        val zeroWindowEngine = Iap2LinkEngine(Iap2LinkConfig(maxOutgoing = 4, controlSessionVersion = 2))
        zeroWindowEngine.start(wiredInitiator = true, nowMillis = 0L)
        zeroWindowEngine.takeOutput()
        val badSync = peerSync(maxOutgoing = 0, maxRetransmissions = 0, retransmissionTimeoutMillis = 0)
        zeroWindowEngine.feed(
            buildFrame(control = 0xC0, sequence = 10, ack = 99, sessionId = 0, payload = badSync.encode()),
            nowMillis = 10L,
        )
        assertEquals(Iap2LinkEngine.State.DEAD, zeroWindowEngine.state())
    }

    @Test
    fun syncResync_scansByteByByteSoValidFrameInsideFirst9BytesIsNotDropped() {
        val engine = negotiatedEngine(
            peerSync = peerSync(maxOutgoing = 4, maxAcknowledgements = 3, maxRetransmissions = 4),
        )
        val payload = byteArrayOf(0x40, 0x40, 0x00, 0x06, 0x43, 0x00)
        val validFrame = buildFrame(
            control = 0x40,
            sequence = 11,
            ack = 99,
            sessionId = Iap2LinkEngine.CONTROL_SESSION_ID,
            payload = payload,
        )

        // Prepend a false 0xFF 0x5A + 1 corrupt byte (offset 3 is inside the 9-byte header window!).
        val corruptedStream = byteArrayOf(0xFF.toByte(), 0x5A, 0x77) + validFrame
        engine.feed(corruptedStream, nowMillis = 50L)

        val controlEvents = drainEvents(engine).filterIsInstance<Iap2LinkEngine.Event.Control>()
        assertEquals("Byte-by-byte resync must recover valid frame at offset 3", 1, controlEvents.size)
        assertArrayEquals(payload, controlEvents[0].bytes)
    }

    @Test
    fun wiredLinkConfig_advertises4096MaxLengthInSynchronizationFrame() {
        val engine = Iap2LinkEngine(Iap2LinkChannel.WIRED_LINK_CONFIG)
        engine.start(wiredInitiator = true, nowMillis = 0L)
        val bytes = engine.takeOutput()
        // Bytes 0..5 are IAP2_MARKER; bytes 6..14 are 9-byte header; bytes 15..(end-2) are SYN payload.
        assertTrue(bytes.size > 6 + 9 + 10)
        val syncPayload = bytes.copyOfRange(6 + 9, bytes.size - 1)
        val decoded = Iap2LinkEngine.SynchronizationPayload.decode(syncPayload)
        assertEquals(4_096, decoded?.maxLength)
    }

    private fun negotiatedEngine(
        localConfig: Iap2LinkConfig = Iap2LinkConfig(maxOutgoing = 4, controlSessionVersion = 2),
        peerSync: Iap2LinkEngine.SynchronizationPayload,
    ): Iap2LinkEngine {
        val engine = Iap2LinkEngine(localConfig)
        engine.start(wiredInitiator = true, nowMillis = 0L)
        engine.takeOutput()
        engine.feed(
            buildFrame(control = 0xC0, sequence = 10, ack = 99, sessionId = 0, payload = peerSync.encode()),
            nowMillis = 10L,
        )
        assertEquals(Iap2LinkEngine.State.NORMAL, engine.state())
        engine.takeOutput()
        drainEvents(engine)
        return engine
    }

    private fun peerSync(
        maxOutgoing: Int,
        maxLength: Int = 65_535,
        retransmissionTimeoutMillis: Int = 4_000,
        acknowledgementTimeoutMillis: Int = 500,
        maxRetransmissions: Int = 4,
        maxAcknowledgements: Int = 3,
    ) = Iap2LinkEngine.SynchronizationPayload(
        maxOutgoing = maxOutgoing,
        maxLength = maxLength,
        retransmissionTimeoutMillis = retransmissionTimeoutMillis,
        acknowledgementTimeoutMillis = acknowledgementTimeoutMillis,
        maxRetransmissions = maxRetransmissions,
        maxAcknowledgements = maxAcknowledgements,
        sessions = listOf(
            Iap2LinkEngine.SessionDescriptor(Iap2LinkEngine.CONTROL_SESSION_ID, 0, 2),
            Iap2LinkEngine.SessionDescriptor(Iap2LinkEngine.FILE_TRANSFER_SESSION_ID, 1, 2),
        ),
    )

    private fun buildFrame(
        control: Int,
        sequence: Int,
        ack: Int,
        sessionId: Int,
        payload: ByteArray?,
    ): ByteArray {
        val length = if (payload == null) 9 else 9 + payload.size + 1
        val header = ByteArray(9)
        header[0] = 0xFF.toByte()
        header[1] = 0x5A
        header[2] = (length ushr 8).toByte()
        header[3] = length.toByte()
        header[4] = control.toByte()
        header[5] = sequence.toByte()
        header[6] = ack.toByte()
        header[7] = sessionId.toByte()
        header[8] = checksum(header, 8).toByte()
        val out = ByteArrayOutputStream(length)
        out.write(header)
        if (payload != null) {
            out.write(payload)
            out.write(checksum(payload, payload.size))
        }
        return out.toByteArray()
    }

    private fun checksum(bytes: ByteArray, count: Int): Int {
        var sum = 0
        for (i in 0 until count) sum += bytes[i].toInt() and 0xff
        return (-sum) and 0xff
    }

    private fun drainEvents(engine: Iap2LinkEngine): List<Iap2LinkEngine.Event> {
        val out = ArrayList<Iap2LinkEngine.Event>()
        while (true) out += engine.pollEvent() ?: break
        return out
    }
}
