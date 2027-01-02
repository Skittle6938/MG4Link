package com.mg4play.carplay.protocol.airplay

import android.app.Application
import com.mg4play.carplay.mfi.MfiAuthenticator
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class AirPlaySessionFixesTest {

    @Test
    fun airPlaySession_fastTapNeverDropsActionDownBeforeActionUp() {
        val harness = LoopbackHarness()
        try {
            val setup1 = harness.setupSession()
            val eventPort = (setup1["eventPort"] as Number).toInt()
            harness.connectEventChannel(eventPort)

            // Wait deterministically for acceptEvent() to install eventSocket + eventCipher.
            harness.awaitEventChannelReady()

            // Rapid taps: 10 back-to-back DOWN/UP pairs with zero sleep guarantee later pairs queue
            // while asyncEventExecutor is busy; EVERY DOWN and UP must arrive in strict FIFO order.
            repeat(10) {
                assertTrue(harness.session.sendTouch(listOf(AirPlayContact(id = 0, x = 0.25, y = 0.5, down = true))))
                assertTrue(harness.session.sendTouch(listOf(AirPlayContact(id = 0, x = 0.25, y = 0.5, down = false))))
            }
            repeat(10) { idx ->
                val downCmd = harness.readEventCommand()
                val upCmd = harness.readEventCommand()
                assertEquals("hidSendReport", downCmd["type"])
                assertEquals("hidSendReport", upCmd["type"])
                val downReport = downCmd["hidReport"] as ByteArray
                val upReport = upCmd["hidReport"] as ByteArray
                assertEquals("Tap #$idx first report must be ACTION_DOWN", 1, downReport[1].toInt() and 0xff)
                assertEquals("Tap #$idx second report must be ACTION_UP", 0, upReport[1].toInt() and 0xff)
            }

            // Drag sequence: DOWN -> several MOVEs -> UP preserves DOWN and UP in strict FIFO order.
            assertTrue(harness.session.sendTouch(listOf(AirPlayContact(id = 0, x = 0.1, y = 0.1, down = true))))
            assertTrue(harness.session.sendTouch(listOf(AirPlayContact(id = 0, x = 0.2, y = 0.2, down = true))))
            assertTrue(harness.session.sendTouch(listOf(AirPlayContact(id = 0, x = 0.3, y = 0.3, down = true))))
            assertTrue(harness.session.sendTouch(listOf(AirPlayContact(id = 0, x = 0.4, y = 0.4, down = false))))

            val dragReports = mutableListOf<ByteArray>()
            while (dragReports.size < 4) {
                val cmd = harness.readEventCommand()
                assertEquals("hidSendReport", cmd["type"])
                val report = cmd["hidReport"] as ByteArray
                dragReports += report
                if ((report[1].toInt() and 0xff) == 0) break
            }
            assertTrue("Expected at least DOWN and UP reports", dragReports.size >= 2)
            assertEquals(1, dragReports.first()[1].toInt() and 0xff)
            assertEquals(0, dragReports.last()[1].toInt() and 0xff)
        } finally {
            harness.close()
        }
    }

    @Test
    fun airPlaySession_concurrentType100AudioStreamsTeardownSelectively() {
        val stoppedAudio = Collections.synchronizedList(mutableListOf<AudioStreamId>())
        val sink = object : MediaSink {
            override fun onAudioStopped(id: AudioStreamId) {
                stoppedAudio += id
            }
        }
        val harness = LoopbackHarness(sink = sink)
        try {
            harness.setupSession()
            // Open two concurrent type=100 streams: media (connId=1001) and alert (connId=1002).
            val setupMedia = harness.rtspPlist(
                "SETUP",
                "rtsp://127.0.0.1/1",
                linkedMapOf(
                    "streams" to listOf(
                        linkedMapOf(
                            "type" to 100,
                            "audioType" to "media",
                            "audioFormat" to 0x8000L,
                            "streamConnectionID" to 1001L,
                        ),
                    ),
                ),
            )
            assertEquals(200, setupMedia.status)

            val setupAlert = harness.rtspPlist(
                "SETUP",
                "rtsp://127.0.0.1/1",
                linkedMapOf(
                    "streams" to listOf(
                        linkedMapOf(
                            "type" to 100,
                            "audioType" to "alert",
                            "audioFormat" to 0x8000L,
                            "streamConnectionID" to 1002L,
                        ),
                    ),
                ),
            )
            assertEquals(200, setupAlert.status)
            stoppedAudio.clear()

            // Tear down ONLY alert -> media must remain alive!
            val tdAlert = harness.rtspPlist(
                "TEARDOWN",
                "rtsp://127.0.0.1/1",
                linkedMapOf(
                    "streams" to listOf(
                        linkedMapOf(
                            "type" to 100,
                            "audioType" to "alert",
                            "streamConnectionID" to 1002L,
                        ),
                    ),
                ),
            )
            assertEquals(200, tdAlert.status)
            assertEquals(listOf(AudioStreamId(100, "alert")), stoppedAudio)
            assertTrue(
                "Media stream must stay active after tearing down alert",
                harness.mediaEngine.hasActiveStream(harness.session, 100),
            )
            assertTrue(100 in harness.session.activeStreams)

            // Now tear down media -> must NOT be skipped even though alert was already torn down!
            stoppedAudio.clear()
            val tdMedia = harness.rtspPlist(
                "TEARDOWN",
                "rtsp://127.0.0.1/1",
                linkedMapOf(
                    "streams" to listOf(
                        linkedMapOf(
                            "type" to 100,
                            "audioType" to "media",
                            "streamConnectionID" to 1001L,
                        ),
                    ),
                ),
            )
            assertEquals(200, tdMedia.status)
            assertEquals(listOf(AudioStreamId(100, "media")), stoppedAudio)
            assertFalse(harness.mediaEngine.hasActiveStream(harness.session, 100))
            assertFalse(100 in harness.session.activeStreams)
        } finally {
            harness.close()
        }
    }

    @Test
    fun airPlaySession_surfacesDisableBluetoothAndDuckUnduckAudioAndHandlesAuthSetupIoError() {
        val disabledByCtor = AtomicReference<String?>(null)
        val disabledByListener = AtomicReference<String?>(null)
        val duckEvents = Collections.synchronizedList(mutableListOf<Pair<Boolean, Double>>())
        val sink = object : MediaSink {
            override fun onAudioDuckChanged(ducked: Boolean, durationSecs: Double) {
                duckEvents += ducked to durationSecs
            }
        }
        val failingMfi = object : MfiAuthenticator {
            override fun protocolMajor(): Int = 3
            override fun readCertificate(maximumOutputLength: Int): ByteArray = throw IOException("MFISocket broken")
            override fun signChallenge(challenge: ByteArray): ByteArray = ByteArray(64)
            override fun deviceId(): Long = 0x300L
            override fun readCertificateSerialNumber(): ByteArray = ByteArray(4)
        }

        val harness = LoopbackHarness(
            sink = sink,
            mfi = failingMfi,
            onDisableBluetooth = { disabledByCtor.set(it) },
            onDisableBluetoothListener = { disabledByListener.set(it) },
        )
        try {
            // /auth-setup catches MFi IOException cleanly -> HTTP 500 without killing the control socket.
            val authReq = byteArrayOf(0x01) + AirPlayCrypto.x25519Generate().publicKey
            val authResp = harness.rtspRaw("POST", "/auth-setup", "application/octet-stream", authReq)
            assertEquals(500, authResp.status)

            harness.setupSession()

            val btResp = harness.rtspPlist(
                "POST",
                "/command",
                linkedMapOf(
                    "type" to "disableBluetooth",
                    "params" to linkedMapOf("deviceID" to "AA:BB:CC:DD:EE:FF"),
                ),
            )
            assertEquals(200, btResp.status)
            assertEquals("AA:BB:CC:DD:EE:FF", disabledByCtor.get())
            assertEquals("AA:BB:CC:DD:EE:FF", disabledByListener.get())

            val duckResp = harness.rtspPlist(
                "POST",
                "/command",
                linkedMapOf(
                    "type" to "duckAudio",
                    "params" to linkedMapOf("durationSecs" to 0.5),
                ),
            )
            assertEquals(200, duckResp.status)

            val unduckResp = harness.rtspPlist(
                "POST",
                "/command",
                linkedMapOf(
                    "type" to "unduckAudio",
                    "params" to linkedMapOf("durationSecs" to 0.25),
                ),
            )
            assertEquals(200, unduckResp.status)
            assertEquals(listOf(true to 0.5, false to 0.25), duckEvents)
        } finally {
            harness.close()
        }
    }

    @Test
    fun airPlaySession_bindsAllFiveSecondarySocketsToSessionLocalAddress() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val harness = LoopbackHarness()
        try {
            val setup1 = harness.setupSession(keepAliveLowPower = true)
            assertTrue((setup1["eventPort"] as Number).toInt() > 0)
            assertTrue((setup1["timingPort"] as Number).toInt() > 0)
            assertTrue((setup1["keepAlivePort"] as Number).toInt() > 0)

            assertEquals(loopback, harness.session.eventLocalAddress)
            assertEquals(loopback, harness.session.keepAliveLocalAddress)
            assertEquals(loopback, harness.session.ntpLocalAddress)

            // Verify ScreenStream and AudioStream also bind explicitly to session.localAddress.
            val screen = ScreenStream(ByteArray(32) { 1 }, bindAddress = harness.session.localAddress)
            val audio = AudioStream(ByteArray(32) { 2 }, streamType = 100, bindAddress = harness.session.localAddress)
            try {
                assertTrue(screen.listen(object : ScreenStream.Listener {}) > 0)
                assertEquals(loopback, screen.boundLocalAddress)

                val (dataPort, controlPort) = audio.listen(object : AudioStream.Listener {})
                assertTrue(dataPort > 0 && controlPort > 0)
                assertEquals(loopback, audio.boundDataLocalAddress)
                assertEquals(loopback, audio.boundControlLocalAddress)
            } finally {
                screen.close()
                audio.close()
            }
        } finally {
            harness.close()
        }
    }

    @Test
    fun carPlayMediaEngine_altScreenCloseAndMainCleanEofKeepSessionHealthy() {
        val screenEvents = Collections.synchronizedList(mutableListOf<Pair<Int, Boolean>>())
        val altClosedLatch = CountDownLatch(1)
        val mainClosedLatch = CountDownLatch(1)
        val sessionEnded = AtomicBoolean(false)

        val sink = object : MediaSink {
            override fun onScreenStreamActive(type: Int, active: Boolean) {
                screenEvents += type to active
                if (type == 111 && !active) altClosedLatch.countDown()
                if (type == 110 && !active) mainClosedLatch.countDown()
            }
        }
        val harness = LoopbackHarness(
            sink = sink,
            onSessionEnded = { sessionEnded.set(true) },
        )
        try {
            harness.setupSession()
            val setupScreens = harness.rtspPlist(
                "SETUP",
                "rtsp://127.0.0.1/1",
                linkedMapOf(
                    "streams" to listOf(
                        linkedMapOf("type" to 110, "streamConnectionID" to 501L),
                        linkedMapOf("type" to 111, "streamConnectionID" to 502L),
                    ),
                ),
            )
            assertEquals(200, setupScreens.status)
            val streams = (setupScreens.plist["streams"] as List<*>).filterIsInstance<Map<*, *>>()
            val mainPort = (streams.first { (it["type"] as Number).toInt() == 110 }["dataPort"] as Number).toInt()
            val altPort = (streams.first { (it["type"] as Number).toInt() == 111 }["dataPort"] as Number).toInt()

            // Close alt-screen (111) with clean EOF -> must tear down ONLY alt-screen, NOT session!
            Socket(InetAddress.getByName("127.0.0.1"), altPort).use { it.shutdownOutput() }
            assertTrue("Expected alt-screen inactive callback", altClosedLatch.await(2, TimeUnit.SECONDS))
            assertFalse("Alt-screen close must not kill CarPlay session", sessionEnded.get())
            assertTrue("Main screen must stay active", harness.mediaEngine.hasActiveStream(harness.session, 110))

            // Close main-screen (110) with clean EOF (racing RTSP TEARDOWN) -> must NOT kill session!
            Socket(InetAddress.getByName("127.0.0.1"), mainPort).use { it.shutdownOutput() }
            assertTrue("Expected main-screen inactive callback", mainClosedLatch.await(2, TimeUnit.SECONDS))
            assertFalse("Clean main-screen EOF must not kill CarPlay session", sessionEnded.get())

            // Control channel is still alive and responsive.
            val ping = harness.rtspPlist("POST", "/command", linkedMapOf("type" to "noop"))
            assertEquals(200, ping.status)
        } finally {
            harness.close()
        }
    }

    @Test
    fun carPlayMediaEngine_startsMicImmediatelyReports16kFeedbackAndStopsCallbacksOnSessionClose() {
        val micStarted = AtomicReference<MicrophoneConfig?>(null)
        val micStoppedCount = AtomicInteger(0)
        val audioStopped = Collections.synchronizedList(mutableListOf<AudioStreamId>())
        val sink = object : MediaSink {
            override fun onMicrophoneStarted(id: AudioStreamId, config: MicrophoneConfig) {
                micStarted.set(config)
            }

            override fun onMicrophoneStopped(id: AudioStreamId) {
                micStoppedCount.incrementAndGet()
            }

            override fun onAudioStopped(id: AudioStreamId) {
                audioStopped += id
            }
        }
        val harness = LoopbackHarness(sink = sink, microphoneEnabled = true)
        try {
            harness.setupSession()
            val setupTel = harness.rtspPlist(
                "SETUP",
                "rtsp://127.0.0.1/1",
                linkedMapOf(
                    "streams" to listOf(
                        linkedMapOf(
                            "type" to 100,
                            "audioType" to "telephony",
                            "audioFormat" to 0x10000000L, // 16 kHz Opus
                            "dataPort" to 45_123,
                            "streamConnectionID" to 9001L,
                        ),
                    ),
                ),
            )
            assertEquals(200, setupTel.status)

            // Microphone uplink must start immediately without waiting for any downlink RTP packet.
            val startedConfig = micStarted.get()
            assertNotNull("Microphone uplink must not wait for first downlink RTP packet", startedConfig)
            assertEquals(16_000, startedConfig!!.sampleRate)
            assertEquals(45_123, startedConfig.port)
            assertEquals(InetAddress.getByName("127.0.0.1"), startedConfig.localAddress)

            // /feedback must report the negotiated 16_000 Hz sample rate (not hardcoded 48_000).
            val feedback = harness.rtspPlist("POST", "/feedback", emptyMap())
            assertEquals(200, feedback.status)
            val fbStreams = (feedback.plist["streams"] as List<*>).filterIsInstance<Map<*, *>>()
            assertEquals(1, fbStreams.size)
            assertEquals(16_000L, fbStreams[0]["sampleRate"])

            // Closing the session must invoke onMicrophoneStopped and onAudioStopped cleanly.
            audioStopped.clear()
            harness.session.close()
            assertEquals(1, micStoppedCount.get())
            assertTrue(AudioStreamId(100, "telephony") in audioStopped)
        } finally {
            harness.close()
        }
    }

    private data class RtspReply(val status: Int, val body: ByteArray) {
        val plist: Map<*, *> get() = BplistCodec.decode(body) as Map<*, *>
    }

    private class LoopbackHarness(
        sink: MediaSink = object : MediaSink {},
        mfi: MfiAuthenticator? = null,
        microphoneEnabled: Boolean = false,
        onDisableBluetooth: (String) -> Unit = {},
        onDisableBluetoothListener: (String) -> Unit = {},
        onSessionEnded: () -> Unit = {},
    ) : Closeable {
        private val loopback = InetAddress.getByName("127.0.0.1")
        private val server = ServerSocket(0, 4, loopback)
        private val clientSocket = Socket(loopback, server.localPort).apply { soTimeout = 5_000 }
        private val acceptedSocket = server.accept()
        private val clientIn = BufferedInputStream(clientSocket.getInputStream())
        private val clientOut = BufferedOutputStream(clientSocket.getOutputStream())
        private var cseq = 0
        private var controlCipher: ControlCipher? = null
        private var encryptedRemainder = ByteArray(0)
        private var plaintextRemainder = ByteArray(0)

        private var eventSocket: Socket? = null
        private var eventIn: BufferedInputStream? = null
        private var eventCipher: ControlCipher? = null
        private var eventEncryptedRemainder = ByteArray(0)
        private var eventPlaintextRemainder = ByteArray(0)
        private val pendingEventMessages = ArrayDeque<RtspMessage.Request>()
        private var sharedSecret: ByteArray? = null

        private val identity = AirPlayIdentity.generate()
        private val clientLt = AirPlayCrypto.ed25519Generate()
        private val pairings = PairingStore().apply { save("test-controller", clientLt.publicKey) }

        val mediaEngine = CarPlayMediaEngine(sink = sink, microphoneEnabled = microphoneEnabled)
        val session = AirPlaySession(
            socket = acceptedSocket,
            config = AirPlayConfig(
                deviceName = "MG4Play",
                deviceId = "AA:BB:CC:DD:EE:FF",
                btMac = "11:22:33:44:55:66",
                main = AirPlayDisplayConfig(1280, 720),
                cluster = AirPlayDisplayConfig(520, 520),
            ),
            identity = identity,
            pairings = pairings,
            mfi = mfi,
            listener = object : AirPlaySessionListener {
                override fun onDisableBluetoothRequested(session: AirPlaySession, deviceId: String) {
                    onDisableBluetoothListener(deviceId)
                }

                override fun onSessionEnded(session: AirPlaySession) {
                    onSessionEnded()
                }
            },
            media = mediaEngine,
            onDisableBluetooth = onDisableBluetooth,
        ).also { it.start() }

        fun setupSession(keepAliveLowPower: Boolean = false): Map<*, *> {
            performPairVerify()
            val body = linkedMapOf<String, Any?>(
                "name" to "TestPhone",
                "deviceID" to "AA:BB:CC:DD:EE:FF",
                "macAddress" to "aa:bb:cc:dd:ee:ff",
                "model" to "iPhone17,1",
                "timingPort" to 0,
                "keepAliveLowPower" to keepAliveLowPower,
            )
            val reply = rtspPlist("SETUP", "rtsp://127.0.0.1/1", body)
            assertEquals(200, reply.status)
            return reply.plist
        }

        fun connectEventChannel(port: Int) {
            val shared = requireNotNull(sharedSecret)
            val sock = Socket(loopback, port).apply { soTimeout = 5_000 }
            eventSocket = sock
            eventIn = BufferedInputStream(sock.getInputStream())
            val readKey = AirPlayCrypto.hkdfSha512(
                shared,
                "Events-Salt".asciiBytes(),
                "Events-Write-Encryption-Key".asciiBytes(),
                32,
            )
            val writeKey = AirPlayCrypto.hkdfSha512(
                shared,
                "Events-Salt".asciiBytes(),
                "Events-Read-Encryption-Key".asciiBytes(),
                32,
            )
            eventCipher = ControlCipher(readKey = readKey, writeKey = writeKey)
        }

        fun awaitEventChannelReady() {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (!session.sendCommand(linkedMapOf("type" to "warmup"))) {
                assertTrue("Timed out waiting for AirPlay event channel", System.nanoTime() < deadline)
                Thread.sleep(10)
            }
            val warmup = readEventCommand()
            assertEquals("warmup", warmup["type"])
        }

        fun readEventCommand(): Map<*, *> {
            val input = requireNotNull(eventIn)
            val cipher = requireNotNull(eventCipher)
            val buf = ByteArray(4_096)
            while (pendingEventMessages.isEmpty()) {
                val parsed = RtspMessage.parseMessages(eventPlaintextRemainder)
                if (parsed.messages.isNotEmpty()) {
                    eventPlaintextRemainder = parsed.rest
                    parsed.messages.forEach { pendingEventMessages.addLast(it) }
                    break
                }
                val count = input.read(buf)
                assertTrue("Unexpected EOF on event socket", count > 0)
                eventEncryptedRemainder += buf.copyOf(count)
                val decrypted = cipher.decrypt(eventEncryptedRemainder)
                eventEncryptedRemainder = decrypted.rest
                eventPlaintextRemainder += decrypted.data
            }
            return BplistCodec.decode(pendingEventMessages.removeFirst().body) as Map<*, *>
        }

        fun rtspPlist(method: String, path: String, payload: Map<String, Any?>): RtspReply {
            val encoded = if (payload.isEmpty()) ByteArray(0) else BplistCodec.encode(payload)
            return rtspRaw(method, path, "application/x-apple-binary-plist", encoded)
        }

        fun rtspRaw(method: String, path: String, contentType: String, body: ByteArray): RtspReply {
            cseq++
            val head = buildString {
                append(method).append(' ').append(path).append(" RTSP/1.0\r\n")
                append("CSeq: ").append(cseq).append("\r\n")
                if (body.isNotEmpty()) {
                    append("Content-Type: ").append(contentType).append("\r\n")
                }
                append("Content-Length: ").append(body.size).append("\r\n\r\n")
            }.toByteArray(Charsets.US_ASCII)
            val wire = head + body
            val outBytes = controlCipher?.encrypt(wire) ?: wire
            clientOut.write(outBytes)
            clientOut.flush()
            return readRtspReply()
        }

        private fun performPairVerify() {
            val clientEph = AirPlayCrypto.x25519Generate()
            val m1 = Tlv8Codec.encode(
                listOf(
                    Tlv8Item(0x06, byteArrayOf(1)),
                    Tlv8Item(0x03, clientEph.publicKey),
                ),
            )
            val r1 = rtspRaw("POST", "/pair-verify", "application/pairing+tlv8", m1)
            assertEquals(200, r1.status)
            val m2 = Tlv8Codec.decode(r1.body)
            val serverEphPub = requireNotNull(m2[0x03])

            val shared = AirPlayCrypto.x25519Shared(clientEph.privateKey, serverEphPub)
            sharedSecret = shared
            val verifyKey = AirPlayCrypto.hkdfSha512(
                shared,
                "Pair-Verify-Encrypt-Salt".asciiBytes(),
                "Pair-Verify-Encrypt-Info".asciiBytes(),
            )
            val controllerId = "test-controller".toByteArray(Charsets.UTF_8)
            val sig = AirPlayCrypto.ed25519Sign(
                clientLt.privateKey,
                concatBytes(clientEph.publicKey, controllerId, serverEphPub),
            )
            val sub = Tlv8Codec.encode(
                listOf(
                    Tlv8Item(0x01, controllerId),
                    Tlv8Item(0x0a, sig),
                ),
            )
            val sealed = AirPlayCrypto.chachaSeal(verifyKey, AirPlayCrypto.nonceLabel("PV-Msg03"), sub)
            val m3 = Tlv8Codec.encode(
                listOf(
                    Tlv8Item(0x06, byteArrayOf(3)),
                    Tlv8Item(0x05, sealed),
                ),
            )
            val r2 = rtspRaw("POST", "/pair-verify", "application/pairing+tlv8", m3)
            assertEquals(200, r2.status)
            assertEquals(4, Tlv8Codec.decode(r2.body)[0x06]?.firstOrNull()?.toInt()?.and(0xff))

            val writeKey = AirPlayCrypto.hkdfSha512(
                shared,
                "Control-Salt".asciiBytes(),
                "Control-Write-Encryption-Key".asciiBytes(),
            )
            val readKey = AirPlayCrypto.hkdfSha512(
                shared,
                "Control-Salt".asciiBytes(),
                "Control-Read-Encryption-Key".asciiBytes(),
            )
            controlCipher = ControlCipher(readKey = readKey, writeKey = writeKey)
        }

        private fun readRtspReply(): RtspReply {
            val buf = ByteArray(4_096)
            while (true) {
                val parsed = RtspMessage.parseMessages(plaintextRemainder)
                if (parsed.messages.isNotEmpty()) {
                    val msg = parsed.messages.first()
                    plaintextRemainder = parsed.rest
                    // Response status line: "RTSP/1.0 200 OK" -> method="RTSP/1.0", path="200"
                    val status = msg.path.toInt()
                    return RtspReply(status, msg.body)
                }
                val count = clientIn.read(buf)
                assertTrue("Unexpected EOF on control socket", count > 0)
                val chunk = buf.copyOf(count)
                val activeCipher = controlCipher
                if (activeCipher != null) {
                    encryptedRemainder += chunk
                    val decrypted = activeCipher.decrypt(encryptedRemainder)
                    encryptedRemainder = decrypted.rest
                    plaintextRemainder += decrypted.data
                } else {
                    plaintextRemainder += chunk
                }
            }
        }

        override fun close() {
            runCatching { eventSocket?.close() }
            runCatching { clientSocket.close() }
            runCatching { session.close() }
            runCatching { server.close() }
        }
    }
}
