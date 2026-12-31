package com.mg4play.carplay.protocol

import android.app.Application
import com.mg4play.carplay.media.DecoderConfigLadder
import com.mg4play.carplay.media.MediaCodecSupport
import com.mg4play.carplay.media.ParameterSetInspector
import com.mg4play.carplay.mfi.MfiAuthenticator
import com.mg4play.carplay.protocol.airplay.AirPlayConfig
import com.mg4play.carplay.protocol.airplay.AirPlayContact
import com.mg4play.carplay.protocol.airplay.AirPlayDisplayConfig
import com.mg4play.carplay.protocol.airplay.AirPlayIdentity
import com.mg4play.carplay.protocol.airplay.AirPlaySession
import com.mg4play.carplay.protocol.airplay.AirPlaySessionListener
import com.mg4play.carplay.protocol.airplay.AudioFormat
import com.mg4play.carplay.protocol.airplay.AudioStreamId
import com.mg4play.carplay.protocol.airplay.CarPlayMediaEngine
import com.mg4play.carplay.protocol.airplay.MediaSink
import com.mg4play.carplay.protocol.airplay.PairingStore
import com.mg4play.carplay.protocol.airplay.VideoCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * End-to-end loopback test running our real [AirPlaySession] + [CarPlayMediaEngine] +
 * [ParameterSetInspector] against `scripts/carplay_simulator.py` on `127.0.0.1` (when Python +
 * cryptography are available on the workstation).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class AirPlaySimulatorLoopbackTest {

    @Test
    fun simulator_completesFullAirPlayMfiVideoAudioTouchLoopback() {
        val repoRoot = File(".").canonicalFile.let { if (it.name == "carplay") it.parentFile else it }
        val simScript = File(repoRoot, "scripts/carplay_simulator.py")
        assumeTrue("Simulator script must exist", simScript.isFile)
        val pyExe = if ((System.getProperty("os.name") ?: "").lowercase().contains("win")) "py" else "python3"
        val hasCrypto = runCatching {
            ProcessBuilder(pyExe, "-c", "import cryptography").start().waitFor() == 0
        }.getOrDefault(false)
        assumeTrue("Python + cryptography package required for simulator loopback test", hasCrypto)

        // Generate an ephemeral EC P-256 keypair simulating MG4's MFi 3.0 chip (raw r||s 64B sig).
        val kpg = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }
        val kp = kpg.generateKeyPair()
        val fakeMfi = object : MfiAuthenticator {
            override fun protocolMajor(): Int = 3
            override fun readCertificate(maximumOutputLength: Int): ByteArray = kp.public.encoded
            override fun signChallenge(challenge: ByteArray): ByteArray {
                val der = Signature.getInstance("NONEwithECDSA").run {
                    initSign(kp.private)
                    update(challenge)
                    sign()
                }
                return derEcdsaToRaw64(der)
            }
            override fun deviceId(): Long = 0x00000300L
            override fun readCertificateSerialNumber(): ByteArray = byteArrayOf(1, 2, 3, 4)
        }

        val sessionActive = CountDownLatch(1)
        val gotConfig = CountDownLatch(1)
        val gotVideoFrames = AtomicInteger(0)
        val gotAudioPackets = AtomicInteger(0)
        val parsedSpsRef = AtomicReference<ParameterSetInspector.H264Sps?>()
        val firstIdrValid = AtomicReference(false)
        val sessionRef = AtomicReference<AirPlaySession?>()

        val sink = object : MediaSink {
            override fun onVideoConfig(type: Int, codecData: ByteArray) {
                val (sps, pps) = MediaCodecSupport.avcParameterSets(codecData)
                if (sps.isNotEmpty() && pps.isNotEmpty()) {
                    parsedSpsRef.set(ParameterSetInspector.parseH264Sps(sps, 0, sps.size))
                    gotConfig.countDown()
                }
            }

            override fun onVideoFrame(type: Int, naluBytes: ByteArray) {
                if (gotVideoFrames.incrementAndGet() == 1) {
                    firstIdrValid.set(MediaCodecSupport.isRandomAccess(naluBytes, VideoCodec.H264))
                }
            }

            override fun onAudioRtp(id: AudioStreamId, format: AudioFormat, rtp: ByteArray, sample: Int) {
                gotAudioPackets.incrementAndGet()
            }
        }

        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val config = AirPlayConfig(
            deviceName = "MG4Play",
            deviceId = "AA:BB:CC:DD:EE:FF",
            btMac = "11:22:33:44:55:66",
            main = AirPlayDisplayConfig(widthPixels = 1280, heightPixels = 720, fps = 60),
            port = port,
        )
        val acceptThread = Thread {
            val sock = server.accept()
            val session = AirPlaySession(
                socket = sock,
                config = config,
                identity = AirPlayIdentity.generate(),
                pairings = PairingStore(),
                mfi = fakeMfi,
                listener = object : AirPlaySessionListener {
                    override fun onSessionActive(session: AirPlaySession) {
                        sessionRef.set(session)
                        sessionActive.countDown()
                        // Wait until the simulator has opened media + event channels, then send
                        // distinct down/up touch reports so CI runner load cannot drop or coalesce them.
                        Thread {
                            if (gotConfig.await(2, TimeUnit.SECONDS)) {
                                Thread.sleep(100)
                                session.sendTouch(listOf(AirPlayContact(0, 0.5, 0.5, true)))
                                Thread.sleep(60)
                                session.sendTouch(listOf(AirPlayContact(0, 0.5, 0.5, false)))
                            }
                        }.apply { isDaemon = true; start() }
                    }
                },
                media = CarPlayMediaEngine(sink = sink, microphoneEnabled = false),
            )
            session.start()
        }.apply { isDaemon = true; start() }

        val proc = try {
            ProcessBuilder(
                pyExe,
                simScript.absolutePath,
                "--host", "127.0.0.1",
                "--port", port.toString(),
                "--duration", "3",
                "--fps", "5",
                "--skip-mfi-verify",
            ).redirectErrorStream(true).start()
        } catch (_: Exception) {
            server.close()
            assumeTrue("Python runtime unavailable", false)
            return
        }

        val output = proc.inputStream.bufferedReader().readText()
        val exitCode = proc.waitFor()
        server.close()
        acceptThread.join(1_000)
        sessionRef.get()?.close()

        assertEquals("Simulator failed:\n$output", 0, exitCode)
        assertTrue("onSessionActive not triggered:\n$output", sessionActive.await(2, TimeUnit.SECONDS))
        assertTrue("H.264 avcC config not parsed:\n$output", gotConfig.await(2, TimeUnit.SECONDS))

        val sps = parsedSpsRef.get()
        assertNotNull("SPS parse failed:\n$output", sps)
        assertEquals(1280, sps!!.width)
        assertEquals(720, sps.height)
        assertTrue("SPS must qualify for MTK enableDecNoReorder=1: $sps", DecoderConfigLadder.isZeroReorderH264(sps))
        assertTrue("Expected >= 3 decrypted video frames, got ${gotVideoFrames.get()}\n$output", gotVideoFrames.get() >= 3)
        assertTrue("First video frame must be valid IDR\n$output", firstIdrValid.get())
        assertTrue("Expected decrypted RTP audio packets, got ${gotAudioPackets.get()}\n$output", gotAudioPackets.get() >= 10)
        assertTrue("Expected simulator to receive MG4Play touch HID event:\n$output", output.contains("[TOUCH #1]"))
    }

    private fun derEcdsaToRaw64(der: ByteArray): ByteArray {
        var idx = 2
        assertEquals(0x02, der[idx++].toInt() and 0xff)
        val rLen = der[idx++].toInt() and 0xff
        val r = der.copyOfRange(idx, idx + rLen)
        idx += rLen
        assertEquals(0x02, der[idx++].toInt() and 0xff)
        val sLen = der[idx++].toInt() and 0xff
        val s = der.copyOfRange(idx, idx + sLen)
        val out = ByteArray(64)
        copyFixed32(r, out, 0)
        copyFixed32(s, out, 32)
        return out
    }

    private fun copyFixed32(src: ByteArray, dst: ByteArray, dstOffset: Int) {
        val trim = if (src.size > 32) src.copyOfRange(src.size - 32, src.size) else src
        trim.copyInto(dst, dstOffset + (32 - trim.size))
    }
}
