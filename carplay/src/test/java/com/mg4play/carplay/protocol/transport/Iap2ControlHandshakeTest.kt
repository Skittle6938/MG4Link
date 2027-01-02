package com.mg4play.carplay.protocol.transport

import com.mg4play.carplay.mfi.MfiAuthenticator
import com.mg4play.carplay.protocol.airplay.AirPlayConfig
import com.mg4play.carplay.protocol.iap2.body.Iap2BodyReader
import com.mg4play.carplay.protocol.iap2.message.Iap2Messages
import com.mg4play.carplay.protocol.iap2.session.Iap2Session
import com.mg4play.carplay.protocol.iap2.wire.Iap2Parameter
import com.mg4play.carplay.protocol.iap2.wire.Iap2WireCodec
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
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

    @Test
    fun identificationInformation_profilesMatchWiredUsb_btRfcomm_andWirelessTunnel() {
        // 1) Wired USB profile: group(16) USBHostTransport on iface 1, PowerSourceUpdate 0xAE03, no 17/24.
        val wiredBody = Iap2BodyReader.of(
            Iap2IdentificationClient.identificationInformation(
                wiredIdentification().copy(
                    vehicleStatusEnabled = true,
                    locationInformationEnabled = true,
                    vehicleSpeedEnabled = true,
                    routeGuidanceEnabled = true,
                ),
            ),
        )
        assertEquals(2, wiredBody.u8(8))
        assertTrue(wiredBody.has(16))
        assertEquals("USBHostTransport", wiredBody.group(16).string(1))
        assertEquals(1, wiredBody.group(16).u8(3))
        assertFalse(wiredBody.has(17))
        assertFalse("Wired USB profile must omit WirelessCarPlayTransport (0x0018)", wiredBody.has(24))
        assertTrue(wiredBody.has(20))
        assertTrue(wiredBody.has(21))
        assertTrue(wiredBody.has(22))
        assertTrue(wiredBody.has(30))
        assertTrue(0xae03 in wiredBody.u16List(6))
        assertFalse(0x5703 in wiredBody.u16List(6))
        assertTrue(0x5200 in wiredBody.u16List(6))
        assertTrue(0x5203 in wiredBody.u16List(6))
        assertTrue(0xa101 in wiredBody.u16List(6))
        assertTrue(0xfffb in wiredBody.u16List(6))
        assertFalse(0x4e0d in wiredBody.u16List(7))
        assertFalse(0x4e0e in wiredBody.u16List(7))
        assertFalse(0x5702 in wiredBody.u16List(7))

        // 2) Wireless BT RFCOMM & AirPlay type-130 tunnel profile: group(17) + group(24) (0x0018), no group(16).
        val wirelessBody = Iap2BodyReader.of(
            Iap2IdentificationClient.identificationInformation(
                wirelessIdentification(btMac = "C4:BB:4C:34:D5:DB", ssid = "MG4-Hotspot-5G").copy(
                    vehicleStatusEnabled = true,
                    locationInformationEnabled = false,
                    routeGuidanceEnabled = true,
                ),
            ),
        )
        assertEquals(0, wirelessBody.u8(8))
        assertFalse("Wireless profile must omit USBHostTransport (0x0010)", wirelessBody.has(16))
        assertTrue("Wireless profile must include BluetoothTransport (0x0011)", wirelessBody.has(17))
        assertArrayEquals(
            byteArrayOf(0xc4.toByte(), 0xbb.toByte(), 0x4c, 0x34, 0xd5.toByte(), 0xdb.toByte()),
            wirelessBody.group(17).bytes(3),
        )
        assertTrue("Wireless profile must include WirelessCarPlayTransport (0x0018)", wirelessBody.has(24))
        assertEquals(1, wirelessBody.group(24).u16(0))
        assertEquals("MG4-Hotspot-5G", wirelessBody.group(24).string(1))
        assertEquals(1, wirelessBody.group(24).u16(3))
        assertTrue(wirelessBody.has(20))
        assertTrue(wirelessBody.has(21))
        assertFalse(wirelessBody.has(22))
        assertTrue(wirelessBody.has(30))
        assertFalse(0xae03 in wirelessBody.u16List(6))
        assertTrue(0x5703 in wirelessBody.u16List(6))
        assertTrue(0x4301 in wirelessBody.u16List(6))
        assertTrue(0xa101 in wirelessBody.u16List(6))
        assertTrue(0x4e0d in wirelessBody.u16List(7))
        assertTrue(0x4e0e in wirelessBody.u16List(7))
        assertTrue(0x5702 in wirelessBody.u16List(7))
        assertTrue(0xa100 in wirelessBody.u16List(7))
        assertTrue(0xa102 in wirelessBody.u16List(7))

        // 3) RouteGuidance disabled: omits group(30) and 0x5200..0x5203 + 0x5200 subscription.
        val noRgBody = Iap2BodyReader.of(
            Iap2IdentificationClient.identificationInformation(
                wirelessIdentification().copy(routeGuidanceEnabled = false),
            ),
        )
        assertFalse(noRgBody.has(30))
        assertFalse(0x5200 in noRgBody.u16List(6))
        assertFalse(0x5203 in noRgBody.u16List(6))
        assertFalse(0x5201 in noRgBody.u16List(7))
        assertFalse(0x5202 in noRgBody.u16List(7))
        assertEquals(
            listOf(0x5000, 0xae00, 0x4157, 0x4154),
            Iap2WiredControlClient.subscriptions(includeRouteGuidance = false).map { it.messageId },
        )
    }

    @Test
    fun airPlayWirelessTunnel_sends0x0018_servesEvNowPlayingRouteGuidance_andSkipsBootstrapMessages() {
        val (clientStream, peerStream) = inMemoryDuplexPair()
        val clientSession = Iap2Session.openTunnel(clientStream, traceContext = "airplay-tunnel-client")
        val peerSession = Iap2Session.openWireless(peerStream, traceContext = "airplay-tunnel-peer")
        val forwardedIds = CopyOnWriteArrayList<Int>()
        val peerError = AtomicReference<Throwable?>(null)
        val peerDone = CountDownLatch(1)
        val clientDone = CountDownLatch(1)

        val peerThread = Thread {
            try {
                assertTrue(peerSession.awaitReady(2_000))
                peerSession.send(Iap2Messages.buildRaw(0xaa00) {}, 2_000)
                assertEquals(0xaa01, peerSession.recv(2_000)!!.messageId)
                peerSession.send(Iap2Messages.buildRaw(0xaa02) { bytes(0, ByteArray(32) { 6 }) }, 2_000)
                assertEquals(0xaa03, peerSession.recv(2_000)!!.messageId)
                peerSession.send(Iap2Messages.buildRaw(0xaa05) {}, 2_000)

                peerSession.send(Iap2Messages.buildRaw(0x1d00) {}, 2_000)
                val idFrame = peerSession.recv(2_000)!!
                assertEquals(0x1d01, idFrame.messageId)
                val idBody = Iap2BodyReader.of(idFrame)
                assertFalse("AirPlay wireless tunnel must not send USBHostTransport", idBody.has(16))
                assertTrue("AirPlay wireless tunnel must include BluetoothTransport", idBody.has(17))
                assertTrue("AirPlay wireless tunnel must include 0x0018 WirelessCarPlayTransport", idBody.has(24))
                assertEquals("MG4-5G", idBody.group(24).string(1))
                assertTrue("AirPlay wireless tunnel must include EV components", idBody.has(20) && idBody.has(21))
                assertTrue("AirPlay wireless tunnel must include RouteGuidance", idBody.has(30))
                peerSession.send(Iap2Messages.buildRaw(0x1d02) {}, 2_000)

                // Drain first 4 subscriptions (window=4), send EV subscribe to ACK window, then drain 5th + EV update.
                assertEquals(
                    listOf(0x5000, 0x5200, 0xae00, 0x4157),
                    List(4) { peerSession.recv(2_000)!!.messageId },
                )
                peerSession.send(Iap2Messages.buildRaw(Iap2VehicleStatus.START_VEHICLE_STATUS_UPDATES) {}, 2_000)
                assertEquals(0x4154, peerSession.recv(2_000)!!.messageId)
                val evUpdate = peerSession.recv(2_000)!!
                assertEquals(Iap2VehicleStatus.VEHICLE_STATUS_UPDATE, evUpdate.messageId)
                assertEquals(310, Iap2BodyReader.of(evUpdate).u16(3))

                // Forwarded NowPlaying (0x5001) and RouteGuidance (0x5201).
                peerSession.send(Iap2Messages.buildRaw(0x5001) {}, 2_000)
                peerSession.send(Iap2Messages.buildRaw(0x5201) {}, 2_000)

                // Tunnel runs with endpointProvider={ null }, so 0x5702/0x4300 must never emit 0x5703/0x4301.
                peerSession.send(Iap2Messages.buildRaw(0x5702) {}, 2_000)
                peerSession.send(Iap2Messages.buildRaw(0x4300) { group(1) { u8(0, 1) } }, 2_000)
                assertNull("Tunnel must not send 0x5703 or 0x4301", peerSession.recv(200))

                val waitUntil = System.currentTimeMillis() + 2_000L
                while (forwardedIds.size < 2 && System.currentTimeMillis() < waitUntil) {
                    Thread.sleep(10)
                }
                assertEquals(listOf(0x5001, 0x5201), forwardedIds.toList())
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
                identification = wirelessIdentification(ssid = "MG4-5G").copy(vehicleStatusEnabled = true),
                endpointProvider = { null },
                timeoutMillis = Iap2WirelessControlClient.NO_TIMEOUT_MILLIS,
                vehicleStatusProvider = VehicleStatusProvider { sampleEvSnapshot() },
                onIncoming = { forwardedIds.add(it.messageId) },
            )
        } finally {
            clientDone.countDown()
            clientSession.close()
            closer.join(2_000)
            peerThread.join(3_000)
        }

        assertNull("Peer failed: ${peerError.get()}", peerError.get())
        assertEquals(Iap2WirelessControlTerminal.CHANNEL_CLOSED, result.terminal)
        assertEquals(2, result.forwardedFrames)
        assertEquals(0, result.wifiConfigurationsSent)
        assertEquals(0, result.carPlayStartSessionsSent)
    }

    @Test
    fun identificationRejection_retriesWithoutRejectedOptionalComponentsAndGatesSubscriptions() {
        val (clientStream, peerStream) = inMemoryDuplexPair()
        val clientSession = Iap2Session.openTunnel(clientStream, traceContext = "reject-retry-client")
        val peerSession = Iap2Session.openWireless(peerStream, traceContext = "reject-retry-peer")
        val locationStartCalls = AtomicInteger(0)
        val evSnapshotCalls = AtomicInteger(0)
        val sharedLocationRequest = Iap2LocationRequest().apply { components = setOf(1, 2) }
        val peerError = AtomicReference<Throwable?>(null)
        val peerDone = CountDownLatch(1)
        val clientDone = CountDownLatch(1)

        val peerThread = Thread {
            try {
                assertTrue(peerSession.awaitReady(2_000))
                peerSession.send(Iap2Messages.buildRaw(0x1d00) {}, 2_000)

                // Attempt 1: contains EV (20,21), Location (22), RouteGuidance (30).
                // Reject EV (20, 21) accompanied by void 0x0006/0x0007 markers (standard iAP2 0x1D03 format).
                val attempt1 = Iap2BodyReader.of(peerSession.recv(2_000)!!)
                assertTrue(attempt1.has(20) && attempt1.has(21) && attempt1.has(22) && attempt1.has(30))
                peerSession.send(
                    Iap2Messages.buildRaw(0x1d03) { void(6); void(7); void(20); void(21) },
                    2_000,
                )

                // Attempt 2: EV stripped, Location & RouteGuidance still present. Reject Location via param 6 (0xFFFB).
                val attempt2 = Iap2BodyReader.of(peerSession.recv(2_000)!!)
                assertFalse(attempt2.has(20))
                assertFalse(attempt2.has(21))
                assertFalse(0xa101 in attempt2.u16List(6))
                assertTrue(attempt2.has(22) && attempt2.has(30))
                peerSession.send(Iap2Messages.buildRaw(0x1d03) { u16List(6, listOf(0xfffb)) }, 2_000)

                // Attempt 3: EV & Location stripped, RouteGuidance still present. Reject RouteGuidance (30).
                val attempt3 = Iap2BodyReader.of(peerSession.recv(2_000)!!)
                assertFalse(attempt3.has(22))
                assertFalse(0xfffb in attempt3.u16List(6))
                assertTrue(attempt3.has(30))
                peerSession.send(Iap2Messages.buildRaw(0x1d03) { void(30) }, 2_000)

                // Attempt 4: All 3 optional components stripped; mandatory wireless 17 & 24 preserved -> accept!
                val attempt4 = Iap2BodyReader.of(peerSession.recv(2_000)!!)
                assertFalse(attempt4.has(20))
                assertFalse(attempt4.has(21))
                assertFalse(attempt4.has(22))
                assertFalse(attempt4.has(30))
                assertFalse(0x5200 in attempt4.u16List(6))
                assertTrue(attempt4.has(17) && attempt4.has(24))
                peerSession.send(Iap2Messages.buildRaw(0x1d02) {}, 2_000)

                // Complete MFi auth.
                peerSession.send(Iap2Messages.buildRaw(0xaa00) {}, 2_000)
                assertEquals(0xaa01, peerSession.recv(2_000)!!.messageId)
                peerSession.send(Iap2Messages.buildRaw(0xaa02) { bytes(0, ByteArray(32) { 7 }) }, 2_000)
                assertEquals(0xaa03, peerSession.recv(2_000)!!.messageId)
                peerSession.send(Iap2Messages.buildRaw(0xaa05) {}, 2_000)

                // Subscriptions must omit 0x5200 because RouteGuidance was stripped!
                assertEquals(
                    listOf(0x5000, 0xae00, 0x4157, 0x4154),
                    List(4) { peerSession.recv(2_000)!!.messageId },
                )

                // Even if peer sends 0xA100 or sharedLocationRequest is armed, neither 0xA101 nor 0xFFFB is sent.
                peerSession.send(Iap2Messages.buildRaw(Iap2VehicleStatus.START_VEHICLE_STATUS_UPDATES) {}, 2_000)
                assertNull("Rejected EV/Location reporters must stay disabled", peerSession.recv(250))
            } catch (t: Throwable) {
                peerError.set(t)
            } finally {
                peerDone.countDown()
                clientDone.await(3, TimeUnit.SECONDS)
                peerSession.close()
            }
        }.apply { isDaemon = true; start() }

        val locationProvider = object : Iap2LocationProvider {
            override fun start(): Boolean {
                locationStartCalls.incrementAndGet()
                return true
            }
            override fun stop() = Unit
            override fun latestNmea(): String = "\$GPGGA,000000.00,0,N,0,E,1,08,1.0,0.0,M,0.0,M,,*00\r\n"
        }

        val closer = closeWhenDone(peerDone, clientSession)
        try {
            Iap2WirelessControlClient(clientSession, Iap2MfiAuthenticationClient(stubMfi())).run(
                identification = wirelessIdentification().copy(
                    vehicleStatusEnabled = true,
                    locationInformationEnabled = true,
                    vehicleSpeedEnabled = true,
                    routeGuidanceEnabled = true,
                ),
                endpointProvider = { null },
                timeoutMillis = 5_000,
                locationProvider = locationProvider,
                vehicleStatusProvider = VehicleStatusProvider {
                    evSnapshotCalls.incrementAndGet()
                    sampleEvSnapshot()
                },
                locationRequest = sharedLocationRequest,
                continueLocationRequest = true,
            )
        } finally {
            clientDone.countDown()
            clientSession.close()
            closer.join(2_000)
            peerThread.join(3_000)
        }

        assertNull("Peer failed: ${peerError.get()}", peerError.get())
        assertEquals("Location provider must never start after 0x0016 rejection", 0, locationStartCalls.get())
        assertEquals("EV provider should only be queried pre-handshake, never after 0x0014/0x0015 rejection", 1, evSnapshotCalls.get())
    }

    @Test
    fun identificationRejection_mandatoryParameterFailsImmediatelyWithoutRetry() {
        val (clientStream, peerStream) = inMemoryDuplexPair()
        val clientSession = Iap2Session.openTunnel(clientStream, traceContext = "reject-mandatory-client")
        val peerSession = Iap2Session.openWireless(peerStream, traceContext = "reject-mandatory-peer")
        val peerError = AtomicReference<Throwable?>(null)
        val peerDone = CountDownLatch(1)
        val clientDone = CountDownLatch(1)

        val peerThread = Thread {
            try {
                assertTrue(peerSession.awaitReady(2_000))
                peerSession.send(Iap2Messages.buildRaw(0x1d00) {}, 2_000)
                assertEquals(0x1d01, peerSession.recv(2_000)!!.messageId)
                // Reject mandatory WirelessCarPlayTransportComponent (0x0018) alongside optional EV (0x0014).
                peerSession.send(Iap2Messages.buildRaw(0x1d03) { void(20); void(24) }, 2_000)
                assertNull("Must not retry 0x1D01 when mandatory 0x0018 is rejected", peerSession.recv(200))
            } catch (t: Throwable) {
                peerError.set(t)
            } finally {
                peerDone.countDown()
                clientDone.await(3, TimeUnit.SECONDS)
                peerSession.close()
            }
        }.apply { isDaemon = true; start() }

        try {
            Iap2IdentificationClient(clientSession).identify(
                wirelessIdentification().copy(vehicleStatusEnabled = true),
                timeoutMillis = 3_000,
            )
            fail("Expected Iap2IdentificationException.Rejected")
        } catch (expected: Iap2IdentificationException.Rejected) {
            assertEquals(setOf(20, 24), expected.parameterIds)
            assertTrue(expected.message!!.contains("0x0018"))
        } finally {
            peerDone.await(3, TimeUnit.SECONDS)
            clientDone.countDown()
            clientSession.close()
            peerThread.join(3_000)
        }

        assertNull("Peer failed: ${peerError.get()}", peerError.get())
    }

    @Test
    fun identificationClient_identifyStandalone_retriesRouteGuidanceRejectionAndRejectsPreStart1D03() {
        // Standalone identify() succeeds after stripping RouteGuidance (0x001E) and returns updated config.
        val (clientStream, peerStream) = inMemoryDuplexPair()
        val clientSession = Iap2Session.open(clientStream, traceContext = "standalone-retry-client")
        val peerSession = Iap2Session.openWireless(peerStream, traceContext = "standalone-retry-peer")
        val peerError = AtomicReference<Throwable?>(null)
        val peerDone = CountDownLatch(1)
        val clientDone = CountDownLatch(1)

        val peerThread = Thread {
            try {
                assertTrue(peerSession.awaitReady(2_000))
                peerSession.send(Iap2Messages.buildRaw(0x1d00) {}, 2_000)
                assertTrue(Iap2BodyReader.of(peerSession.recv(2_000)!!).has(30))
                peerSession.send(
                    Iap2Messages.buildRaw(0x1d03) { u16List(7, listOf(0x5201, 0x5202)) },
                    2_000,
                )
                val retried = Iap2BodyReader.of(peerSession.recv(2_000)!!)
                assertFalse(retried.has(30))
                assertFalse(0x5201 in retried.u16List(7))
                peerSession.send(Iap2Messages.buildRaw(0x1d02) {}, 2_000)
            } catch (t: Throwable) {
                peerError.set(t)
            } finally {
                peerDone.countDown()
                clientDone.await(3, TimeUnit.SECONDS)
                peerSession.close()
            }
        }.apply { isDaemon = true; start() }

        val accepted = try {
            Iap2IdentificationClient(clientSession).identify(wiredIdentification(), timeoutMillis = 3_000)
        } finally {
            peerDone.await(3, TimeUnit.SECONDS)
            clientDone.countDown()
            clientSession.close()
            peerThread.join(3_000)
        }
        assertNull("Peer failed: ${peerError.get()}", peerError.get())
        assertFalse(accepted.routeGuidanceEnabled)

        // 0x1D03 arriving before any 0x1D00/0x1D01 must fail immediately even for an optional param.
        val (preClientStream, prePeerStream) = inMemoryDuplexPair()
        val preClientSession = Iap2Session.open(preClientStream, traceContext = "pre-start-reject-client")
        val prePeerSession = Iap2Session.openWireless(prePeerStream, traceContext = "pre-start-reject-peer")
        val prePeerDone = CountDownLatch(1)
        val preClientDone = CountDownLatch(1)
        val prePeerError = AtomicReference<Throwable?>(null)
        val prePeerThread = Thread {
            try {
                assertTrue(prePeerSession.awaitReady(2_000))
                prePeerSession.send(Iap2Messages.buildRaw(0x1d03) { void(30) }, 2_000)
                assertNull("Must not send 0x1D01 when 0x1D03 arrives before 0x1D00", prePeerSession.recv(200))
            } catch (t: Throwable) {
                prePeerError.set(t)
            } finally {
                prePeerDone.countDown()
                preClientDone.await(3, TimeUnit.SECONDS)
                prePeerSession.close()
            }
        }.apply { isDaemon = true; start() }
        try {
            Iap2IdentificationClient(preClientSession).identify(wiredIdentification(), timeoutMillis = 3_000)
            fail("Expected Iap2IdentificationException.Rejected for pre-start 0x1D03")
        } catch (expected: Iap2IdentificationException.Rejected) {
            assertEquals(setOf(30), expected.parameterIds)
        } finally {
            prePeerDone.await(3, TimeUnit.SECONDS)
            preClientDone.countDown()
            preClientSession.close()
            prePeerThread.join(3_000)
        }
        assertNull("Pre-start peer failed: ${prePeerError.get()}", prePeerError.get())

        // Pure helper edge cases: empty 0x1D03, empty/odd param 6, mandatory msg in param 6/7, already disabled.
        val allOn = wirelessIdentification().copy(
            vehicleStatusEnabled = true,
            locationInformationEnabled = true,
            vehicleSpeedEnabled = true,
            routeGuidanceEnabled = true,
        )
        assertNull(Iap2IdentificationClient.stripRejectedOptionalComponents(allOn, emptyList()))
        assertNull(Iap2IdentificationClient.stripRejectedOptionalComponents(allOn, listOf(Iap2Parameter(24, ByteArray(0)))))
        assertNull(Iap2IdentificationClient.stripRejectedOptionalComponents(allOn, listOf(Iap2Parameter(16, ByteArray(0)))))
        assertNull(Iap2IdentificationClient.stripRejectedOptionalComponents(allOn, listOf(Iap2Parameter(17, ByteArray(0)))))
        assertNull(Iap2IdentificationClient.stripRejectedOptionalComponents(allOn, listOf(Iap2Parameter(6, ByteArray(0)))))
        assertNull(
            Iap2IdentificationClient.stripRejectedOptionalComponents(
                allOn,
                listOf(Iap2Parameter(6, ByteArray(0)), Iap2Parameter(7, ByteArray(0))),
            ),
        )
        assertNull(Iap2IdentificationClient.stripRejectedOptionalComponents(allOn, listOf(Iap2Parameter(6, byteArrayOf(0x52)))))
        assertNull(
            Iap2IdentificationClient.stripRejectedOptionalComponents(
                allOn,
                listOf(
                    Iap2Parameter(6, ByteArray(0)),
                    Iap2Parameter(7, ByteArray(0)),
                    Iap2Parameter(20, ByteArray(0)),
                    Iap2Parameter(24, ByteArray(0)),
                ),
            ),
        )
        val strippedVoidMsgListsWithEv = Iap2IdentificationClient.stripRejectedOptionalComponents(
            allOn,
            listOf(
                Iap2Parameter(6, ByteArray(0)),
                Iap2Parameter(7, ByteArray(0)),
                Iap2Parameter(20, ByteArray(0)),
                Iap2Parameter(21, ByteArray(0)),
            ),
        )
        assertNotNull(strippedVoidMsgListsWithEv)
        assertFalse(strippedVoidMsgListsWithEv!!.vehicleStatusEnabled)
        assertTrue(strippedVoidMsgListsWithEv.locationInformationEnabled)
        assertTrue(strippedVoidMsgListsWithEv.routeGuidanceEnabled)
        assertNull(
            Iap2IdentificationClient.stripRejectedOptionalComponents(
                allOn,
                listOf(Iap2Parameter(6, Iap2WireCodec.u16List(listOf(0x4301)))),
            ),
        )
        assertNull(
            Iap2IdentificationClient.stripRejectedOptionalComponents(
                allOn,
                listOf(Iap2Parameter(7, Iap2WireCodec.u16List(listOf(0x5001)))),
            ),
        )
        assertNull(
            Iap2IdentificationClient.stripRejectedOptionalComponents(
                allOn.copy(vehicleStatusEnabled = false),
                listOf(Iap2Parameter(20, ByteArray(0))),
            ),
        )
        val strippedEvAndLoc = Iap2IdentificationClient.stripRejectedOptionalComponents(
            allOn,
            listOf(
                Iap2Parameter(20, ByteArray(0)),
                Iap2Parameter(21, ByteArray(0)),
                Iap2Parameter(7, Iap2WireCodec.u16List(listOf(0xfffa, 0xfffc))),
            ),
        )
        assertNotNull(strippedEvAndLoc)
        assertFalse(strippedEvAndLoc!!.vehicleStatusEnabled)
        assertFalse(strippedEvAndLoc.locationInformationEnabled)
        assertFalse(strippedEvAndLoc.vehicleSpeedEnabled)
        assertTrue(strippedEvAndLoc.routeGuidanceEnabled)
    }

    private fun sampleEvSnapshot() = VehicleStatusSnapshot(
        rangeKm = 310,
        rangeWarning = false,
        batteryPercent = 78.5,
        currentChargeWh = 50_240L,
        maxChargeWh = 64_000L,
        maxRangeKm = 400,
        charging = false,
    )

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

    private fun wirelessIdentification(
        btMac: String = "11:22:33:44:55:66",
        ssid: String = "MG4-AP",
    ) = Iap2IdentificationConfig(
        name = "MG4Play",
        modelIdentifier = "MG4Play",
        manufacturer = "MG",
        serialNumber = "MG4-0001",
        firmwareVersion = "0.1.0",
        hardwareVersion = "MT2712",
        carPlayUsbInterfaceNumber = 1,
        wireless = Iap2WirelessIdentification(btMac, ssid),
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
