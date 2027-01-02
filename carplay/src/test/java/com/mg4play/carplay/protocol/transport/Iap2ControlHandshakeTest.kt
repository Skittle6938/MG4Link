package com.mg4play.carplay.protocol.transport

import com.mg4play.carplay.mfi.MfiAuthenticator
import com.mg4play.carplay.protocol.airplay.AirPlayConfig
import com.mg4play.carplay.protocol.iap2.body.Iap2BodyReader
import com.mg4play.carplay.protocol.iap2.message.Iap2Messages
import com.mg4play.carplay.protocol.iap2.session.Iap2Session
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Iap2ControlHandshakeTest {

    @Test
    fun wiredControlClient_handlesMfiBeforeIdentificationOrder() {
        val (clientStream, peerStream) = inMemoryDuplexPair()
        val clientSession = Iap2Session.open(clientStream, traceContext = "wired-auth-first-client")
        val peerSession = Iap2Session.openWireless(peerStream, traceContext = "wired-auth-first-peer")
        val peerError = AtomicReference<Throwable?>(null)
        val peerDone = CountDownLatch(1)
        val clientDone = CountDownLatch(1)

        val peerThread = Thread {
            try {
                assertTrue(peerSession.awaitReady(2_000))
                // MFi authentication FIRST (0xAA00 before 0x1D00), matching real iOS wired USB behavior.
                peerSession.send(Iap2Messages.buildRaw(0xaa00) {}, 2_000)
                assertEquals(0xaa01, peerSession.recv(2_000)!!.messageId)
                peerSession.send(Iap2Messages.buildRaw(0xaa02) { bytes(0, ByteArray(32) { 1 }) }, 2_000)
                assertEquals(0xaa03, peerSession.recv(2_000)!!.messageId)
                peerSession.send(Iap2Messages.buildRaw(0xaa05) {}, 2_000)

                // Identification SECOND (0x1D00 -> 0x1D01 -> 0x1D02).
                peerSession.send(Iap2Messages.buildRaw(0x1d00) {}, 2_000)
                assertEquals(0x1d01, peerSession.recv(2_000)!!.messageId)
                peerSession.send(Iap2Messages.buildRaw(0x1d02) {}, 2_000)

                // Drain first 4 setup frames (maxOutgoing=4), then send 0x4300 to ACK & trigger 0x4301.
                assertEquals(
                    listOf(0xae03, 0x5000, 0x5200, 0xae00),
                    List(4) { peerSession.recv(2_000)!!.messageId },
                )
                peerSession.send(Iap2Messages.buildRaw(0x4300) { group(0) { u8(0, 1) } }, 2_000)
                assertEquals(0x4157, peerSession.recv(2_000)!!.messageId)
                assertEquals(0x4154, peerSession.recv(2_000)!!.messageId)
                val startFrame = peerSession.recv(2_000)
                assertNotNull(startFrame)
                assertEquals(0x4301, startFrame!!.messageId)
            } catch (t: Throwable) {
                peerError.set(t)
            } finally {
                peerDone.countDown()
                clientDone.await(3, TimeUnit.SECONDS)
                peerSession.close()
            }
        }.apply { isDaemon = true; start() }

        val closer = closeWhenDone(peerDone, clientSession)
        val result = try {
            Iap2WiredControlClient(clientSession, Iap2MfiAuthenticationClient(stubMfi())).run(
                identification = wiredIdentification(),
                endpoint = wiredEndpoint(),
                availableCurrentMilliAmps = 2_400,
                timeoutMillis = 5_000,
            )
        } finally {
            clientDone.countDown()
            clientSession.close()
            closer.join(2_000)
            peerThread.join(3_000)
        }

        assertNull("Peer failed: ${peerError.get()}", peerError.get())
        assertEquals(Iap2WiredControlStage.CARPLAY_START_SENT, result.stage)
        assertEquals(1, result.carPlayStartSessionsSent)
    }

    @Test
    fun wiredControlClient_handlesInterleavedAuthAndIdentificationAndDeferred4300() {
        val (clientStream, peerStream) = inMemoryDuplexPair()
        val clientSession = Iap2Session.open(clientStream, traceContext = "wired-interleaved-client")
        val peerSession = Iap2Session.openWireless(peerStream, traceContext = "wired-interleaved-peer")
        val peerError = AtomicReference<Throwable?>(null)
        val peerDone = CountDownLatch(1)
        val clientDone = CountDownLatch(1)

        val peerThread = Thread {
            try {
                assertTrue(peerSession.awaitReady(2_000))
                // Interleaved: 0x1D00 -> 0xAA00 -> 0x1D02 -> early 0x4300 -> 0xAA02 -> 0xAA05.
                peerSession.send(Iap2Messages.buildRaw(0x1d00) {}, 2_000)
                assertEquals(0x1d01, peerSession.recv(2_000)!!.messageId)
                peerSession.send(Iap2Messages.buildRaw(0xaa00) {}, 2_000)
                assertEquals(0xaa01, peerSession.recv(2_000)!!.messageId)
                peerSession.send(Iap2Messages.buildRaw(0x1d02) {}, 2_000)
                peerSession.send(Iap2Messages.buildRaw(0x4300) { group(0) { u8(0, 1) } }, 2_000)
                peerSession.send(Iap2Messages.buildRaw(0xaa02) { bytes(0, ByteArray(32) { 2 }) }, 2_000)
                assertEquals(0xaa03, peerSession.recv(2_000)!!.messageId)
                peerSession.send(Iap2Messages.buildRaw(0xaa05) {}, 2_000)

                // Drain first 4 setup frames, then send a benign frame so peer ACKs the window.
                assertEquals(
                    listOf(0xae03, 0x5000, 0x5200, 0xae00),
                    List(4) { peerSession.recv(2_000)!!.messageId },
                )
                peerSession.send(Iap2Messages.buildRaw(0x4e09) { string(0, "iPhone") }, 2_000)
                assertEquals(0x4157, peerSession.recv(2_000)!!.messageId)
                assertEquals(0x4154, peerSession.recv(2_000)!!.messageId)
                // Deferred 0x4300 must now produce 0x4301 without peer re-sending 0x4300.
                assertEquals(0x4301, peerSession.recv(2_000)!!.messageId)
            } catch (t: Throwable) {
                peerError.set(t)
            } finally {
                peerDone.countDown()
                clientDone.await(3, TimeUnit.SECONDS)
                peerSession.close()
            }
        }.apply { isDaemon = true; start() }

        val closer = closeWhenDone(peerDone, clientSession)
        val result = try {
            Iap2WiredControlClient(clientSession, Iap2MfiAuthenticationClient(stubMfi())).run(
                identification = wiredIdentification(),
                endpoint = wiredEndpoint(),
                availableCurrentMilliAmps = 2_400,
                timeoutMillis = 5_000,
            )
        } finally {
            clientDone.countDown()
            clientSession.close()
            closer.join(2_000)
            peerThread.join(3_000)
        }

        assertNull("Peer failed: ${peerError.get()}", peerError.get())
        assertEquals(1, result.carPlayStartSessionsSent)
    }

    @Test
    fun wiredControlClient_notifyUsb0ReadySendsDeferred4301WithoutSecond4300() {
        val (clientStream, peerStream) = inMemoryDuplexPair()
        val clientSession = Iap2Session.open(clientStream, traceContext = "wired-late-usb0-client")
        val peerSession = Iap2Session.openWireless(peerStream, traceContext = "wired-late-usb0-peer")
        val endpointRef = AtomicReference<Iap2WiredCarPlayEndpoint?>(null)
        val client = Iap2WiredControlClient(clientSession, Iap2MfiAuthenticationClient(stubMfi()))
        val peerError = AtomicReference<Throwable?>(null)
        val peerDone = CountDownLatch(1)
        val clientDone = CountDownLatch(1)

        val peerThread = Thread {
            try {
                assertTrue(peerSession.awaitReady(2_000))
                peerSession.send(Iap2Messages.buildRaw(0x1d00) {}, 2_000)
                assertEquals(0x1d01, peerSession.recv(2_000)!!.messageId)
                peerSession.send(Iap2Messages.buildRaw(0x1d02) {}, 2_000)
                peerSession.send(Iap2Messages.buildRaw(0xaa00) {}, 2_000)
                assertEquals(0xaa01, peerSession.recv(2_000)!!.messageId)
                peerSession.send(Iap2Messages.buildRaw(0xaa02) { bytes(0, ByteArray(32) { 3 }) }, 2_000)
                assertEquals(0xaa03, peerSession.recv(2_000)!!.messageId)
                peerSession.send(Iap2Messages.buildRaw(0xaa05) {}, 2_000)

                assertEquals(
                    listOf(0xae03, 0x5000, 0x5200, 0xae00),
                    List(4) { peerSession.recv(2_000)!!.messageId },
                )

                // Send single 0x4300 while usb0 endpoint is still null -> skipped & marked pending.
                peerSession.send(Iap2Messages.buildRaw(0x4300) { group(0) { u8(0, 1) } }, 2_000)
                assertEquals(0x4157, peerSession.recv(2_000)!!.messageId)
                assertEquals(0x4154, peerSession.recv(2_000)!!.messageId)
                assertNull(peerSession.recv(150))
                assertTrue("Pending 0x4300 state must be remembered", client.isCarPlayStartPending)

                // usb0 IPv6 arrives late -> notifyUsb0Ready() must send 0x4301 without another 0x4300.
                endpointRef.set(wiredEndpoint())
                client.notifyUsb0Ready()
                val delayedStart = peerSession.recv(2_000)
                assertNotNull("Expected 0x4301 after notifyUsb0Ready()", delayedStart)
                assertEquals(0x4301, delayedStart!!.messageId)
                assertFalse(client.isCarPlayStartPending)
            } catch (t: Throwable) {
                peerError.set(t)
            } finally {
                peerDone.countDown()
                clientDone.await(3, TimeUnit.SECONDS)
                peerSession.close()
            }
        }.apply { isDaemon = true; start() }

        val closer = closeWhenDone(peerDone, clientSession)
        val result = try {
            client.run(
                identification = wiredIdentification(),
                endpointProvider = { endpointRef.get() },
                availableCurrentMilliAmps = 2_400,
                timeoutMillis = 5_000,
            )
        } finally {
            clientDone.countDown()
            clientSession.close()
            closer.join(2_000)
            peerThread.join(3_000)
        }

        assertNull("Peer failed: ${peerError.get()}", peerError.get())
        assertEquals(1, result.carPlayStartSessionsSent)
        assertEquals(12_000L, Iap2WiredControlClient.DEFAULT_USB0_WAIT_MS)
    }

    @Test
    fun wirelessControlClient_handlesAuthFirst_readsLiveLazyEndpoint_andSkips4301WhenUnavailable() {
        val (clientStream, peerStream) = inMemoryDuplexPair()
        val clientSession = Iap2Session.openWireless(clientStream, traceContext = "wireless-test-client")
        val peerSession = Iap2Session.open(peerStream, traceContext = "wireless-test-peer")
        val liveEndpoint = AtomicReference(wirelessEndpoint(ip = "192.168.43.10", channel = 36))
        val peerError = AtomicReference<Throwable?>(null)
        val peerDone = CountDownLatch(1)
        val clientDone = CountDownLatch(1)

        val peerThread = Thread {
            try {
                assertTrue(peerSession.awaitReady(2_000))
                // MFi before Identification over wireless BT too.
                peerSession.send(Iap2Messages.buildRaw(0xaa00) {}, 2_000)
                assertEquals(0xaa01, peerSession.recv(2_000)!!.messageId)
                peerSession.send(Iap2Messages.buildRaw(0xaa02) { bytes(0, ByteArray(32) { 4 }) }, 2_000)
                assertEquals(0xaa03, peerSession.recv(2_000)!!.messageId)
                peerSession.send(Iap2Messages.buildRaw(0xaa05) {}, 2_000)

                peerSession.send(Iap2Messages.buildRaw(0x1d00) {}, 2_000)
                assertEquals(0x1d01, peerSession.recv(2_000)!!.messageId)
                peerSession.send(Iap2Messages.buildRaw(0x1d02) {}, 2_000)

                // Drain all 5 subscriptions.
                assertEquals(
                    listOf(0x5000, 0x5200, 0xae00, 0x4157, 0x4154),
                    List(5) { peerSession.recv(2_000)!!.messageId },
                )

                // 0x4300 reporting wirelessAvailable == false must skip 0x4301.
                peerSession.send(Iap2Messages.buildRaw(0x4300) { group(1) { u8(0, 0) } }, 2_000)
                assertNull("Must skip 0x4301 when wirelessAvailable=false", peerSession.recv(200))

                // SoftAP IP/channel updates dynamically before 0x5702 and 0x4300.
                liveEndpoint.set(wirelessEndpoint(ip = "192.168.43.20", channel = 44))
                peerSession.send(Iap2Messages.buildRaw(0x5702) {}, 2_000)
                val wifiCfg = peerSession.recv(2_000)
                assertNotNull(wifiCfg)
                assertEquals(0x5703, wifiCfg!!.messageId)
                assertEquals(44, Iap2BodyReader.of(wifiCfg).u8(4))

                // 0x4300 reporting wirelessAvailable == true must send live 192.168.43.20 & channel 44.
                peerSession.send(Iap2Messages.buildRaw(0x4300) { group(1) { u8(0, 1) } }, 2_000)
                val startFrame = peerSession.recv(2_000)
                assertNotNull(startFrame)
                assertEquals(0x4301, startFrame!!.messageId)
                val wirelessGroup = Iap2BodyReader.of(startFrame).group(1)
                assertEquals(44, wirelessGroup.u8(2))
                assertEquals("192.168.43.20", wirelessGroup.string(3))
            } catch (t: Throwable) {
                peerError.set(t)
            } finally {
                peerDone.countDown()
                clientDone.await(3, TimeUnit.SECONDS)
                peerSession.close()
            }
        }.apply { isDaemon = true; start() }

        val closer = closeWhenDone(peerDone, clientSession)
        val result = try {
            Iap2WirelessControlClient(clientSession, Iap2MfiAuthenticationClient(stubMfi())).run(
                identification = wirelessIdentification(),
                endpointProvider = { liveEndpoint.get() },
                timeoutMillis = 5_000,
            )
        } finally {
            clientDone.countDown()
            clientSession.close()
            closer.join(2_000)
            peerThread.join(3_000)
        }

        assertNull("Peer failed: ${peerError.get()}", peerError.get())
        assertEquals(1, result.wifiConfigurationsSent)
        assertEquals(1, result.carPlayStartSessionsSent)
    }

    @Test
    fun wirelessControlClient_noTimeoutMillis_usesOverflowFreeDeadlineAndRunsUntilClosed() {
        // Direct regression check for negative and near-zero System.nanoTime() values with NO_TIMEOUT_MILLIS.
        for (startNanos in listOf(-5_000_000L, 0L, 500L, Long.MAX_VALUE - 10_000L)) {
            var now = startNanos
            val deadline = Iap2ControlDeadline(Iap2WirelessControlClient.NO_TIMEOUT_MILLIS) { now }
            assertEquals(Iap2ControlDeadline.MAX_POLL_MILLIS, deadline.remainingMillis())
            now += 59_000L * 1_000_000L
            assertEquals(1_000L, deadline.remainingMillis())
            deadline.authenticated()
            // After authentication, NO_TIMEOUT_MILLIS stays unlimited indefinitely without wrapping.
            now += 10_000_000L * 1_000_000L
            assertEquals(Iap2ControlDeadline.MAX_POLL_MILLIS, deadline.remainingMillis())
        }

        // End-to-end wireless tunnel mode (timeoutMillis = NO_TIMEOUT_MILLIS, endpointProvider = { null }).
        val (clientStream, peerStream) = inMemoryDuplexPair()
        val clientSession = Iap2Session.openWireless(clientStream, traceContext = "wireless-unlimited-client")
        val peerSession = Iap2Session.open(peerStream, traceContext = "wireless-unlimited-peer")
        val forwarded = AtomicReference<Int?>(null)
        val peerError = AtomicReference<Throwable?>(null)
        val peerDone = CountDownLatch(1)
        val clientDone = CountDownLatch(1)

        val peerThread = Thread {
            try {
                assertTrue(peerSession.awaitReady(2_000))
                peerSession.send(Iap2Messages.buildRaw(0x1d00) {}, 2_000)
                assertEquals(0x1d01, peerSession.recv(2_000)!!.messageId)
                peerSession.send(Iap2Messages.buildRaw(0x1d02) {}, 2_000)
                peerSession.send(Iap2Messages.buildRaw(0xaa00) {}, 2_000)
                assertEquals(0xaa01, peerSession.recv(2_000)!!.messageId)
                peerSession.send(Iap2Messages.buildRaw(0xaa02) { bytes(0, ByteArray(32) { 5 }) }, 2_000)
                assertEquals(0xaa03, peerSession.recv(2_000)!!.messageId)
                peerSession.send(Iap2Messages.buildRaw(0xaa05) {}, 2_000)

                assertEquals(
                    listOf(0x5000, 0x5200, 0xae00, 0x4157, 0x4154),
                    List(5) { peerSession.recv(2_000)!!.messageId },
                )

                // Forward a NowPlayingUpdate (0x5001) and verify no timeout / error occurs.
                peerSession.send(Iap2Messages.buildRaw(0x5001) {}, 2_000)
                val deadlineMs = System.currentTimeMillis() + 2_000L
                while (forwarded.get() == null && System.currentTimeMillis() < deadlineMs) {
                    Thread.sleep(10)
                }
                assertEquals(0x5001, forwarded.get())
            } catch (t: Throwable) {
                peerError.set(t)
            } finally {
                peerDone.countDown()
                clientDone.await(3, TimeUnit.SECONDS)
                peerSession.close()
            }
        }.apply { isDaemon = true; start() }

        val closer = closeWhenDone(peerDone, clientSession)
        val result = try {
            Iap2WirelessControlClient(clientSession, Iap2MfiAuthenticationClient(stubMfi())).run(
                identification = wirelessIdentification(),
                endpointProvider = { null },
                timeoutMillis = Iap2WirelessControlClient.NO_TIMEOUT_MILLIS,
                onIncoming = { forwarded.set(it.messageId) },
            )
        } finally {
            clientDone.countDown()
            clientSession.close()
            closer.join(2_000)
            peerThread.join(3_000)
        }

        assertNull("Peer failed: ${peerError.get()}", peerError.get())
        assertEquals(Iap2WirelessControlTerminal.CHANNEL_CLOSED, result.terminal)
        assertEquals(1, result.forwardedFrames)
        assertEquals(0, result.carPlayStartSessionsSent)
    }

    private fun closeWhenDone(peerDone: CountDownLatch, session: Iap2Session): Thread =
        Thread {
            if (peerDone.await(4, TimeUnit.SECONDS)) {
                runCatching { session.close() }
            }
        }.apply { isDaemon = true; start() }

    private fun stubMfi(): MfiAuthenticator = object : MfiAuthenticator {
        override fun protocolMajor(): Int = 3
        override fun readCertificate(maximumOutputLength: Int): ByteArray = byteArrayOf(0x30, 0x01)
        override fun signChallenge(challenge: ByteArray): ByteArray = ByteArray(64) { 0x42 }
        override fun deviceId(): Long = 0x300L
        override fun readCertificateSerialNumber(): ByteArray = byteArrayOf(1, 2, 3, 4)
    }

    private fun wiredIdentification() = Iap2IdentificationConfig(
        name = "MG4Play",
        modelIdentifier = "MG4Play",
        manufacturer = "MG",
        serialNumber = "MG4-0001",
        firmwareVersion = "0.1.0",
        hardwareVersion = "MT2712",
        carPlayUsbInterfaceNumber = 1,
    )

    private fun wirelessIdentification() = Iap2IdentificationConfig(
        name = "MG4Play",
        modelIdentifier = "MG4Play",
        manufacturer = "MG",
        serialNumber = "MG4-0001",
        firmwareVersion = "0.1.0",
        hardwareVersion = "MT2712",
        carPlayUsbInterfaceNumber = 1,
        wireless = Iap2WirelessIdentification("11:22:33:44:55:66", "MG4-AP"),
    )

    private fun wiredEndpoint() = Iap2WiredCarPlayEndpoint(
        ipv6Addresses = listOf("fe80::1"),
        airPlayPort = 7001,
        publicKey = "00".repeat(32),
        sourceVersion = AirPlayConfig.DEFAULT_SOURCE_VERSION,
        deviceIdentifier = "AA:BB:CC:DD:EE:FF",
    )

    private fun wirelessEndpoint(ip: String, channel: Int) = Iap2WirelessCarPlayEndpoint(
        ssid = "MG4-AP",
        passphrase = "password1234",
        channel = channel,
        security = Iap2WirelessSecurity.WPA_WPA2,
        ipAddresses = listOf(ip),
        airPlayPort = 7001,
        deviceIdentifier = "AA:BB:CC:DD:EE:FF",
        publicKey = "00".repeat(32),
        sourceVersion = AirPlayConfig.DEFAULT_SOURCE_VERSION,
    )

    private fun inMemoryDuplexPair(): Pair<BlockingDuplexByteStream, BlockingDuplexByteStream> {
        val aToB = LinkedBlockingQueue<Byte>()
        val bToA = LinkedBlockingQueue<Byte>()
        val aClosed = AtomicBoolean(false)
        val bClosed = AtomicBoolean(false)

        fun stream(
            rx: LinkedBlockingQueue<Byte>,
            tx: LinkedBlockingQueue<Byte>,
            selfClosed: AtomicBoolean,
            peerClosed: AtomicBoolean,
        ) = object : BlockingDuplexByteStream {
            override fun send(data: ByteArray) {
                if (selfClosed.get()) throw java.io.IOException("closed")
                if (peerClosed.get()) return
                for (b in data) tx.offer(b)
            }

            override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? {
                if (selfClosed.get()) return ByteArray(0)
                val first = rx.poll(timeoutMillis, TimeUnit.MILLISECONDS)
                    ?: return if (selfClosed.get() || peerClosed.get()) ByteArray(0) else null
                val out = ByteArrayOutputStream(minOf(maxBytes, 256))
                out.write(first.toInt() and 0xff)
                while (out.size() < maxBytes) {
                    val next = rx.poll() ?: break
                    out.write(next.toInt() and 0xff)
                }
                return out.toByteArray()
            }

            override fun close() {
                selfClosed.set(true)
            }
        }

        return stream(bToA, aToB, aClosed, bClosed) to stream(aToB, bToA, bClosed, aClosed)
    }
}
