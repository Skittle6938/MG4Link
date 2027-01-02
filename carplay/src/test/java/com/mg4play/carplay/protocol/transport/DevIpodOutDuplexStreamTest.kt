package com.mg4play.carplay.protocol.transport

import android.app.Application
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class DevIpodOutDuplexStreamTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun duplexStream_sendsReceivesSlicesTimesOutAndHandlesEof() {
        val deviceToHostOut = PipedOutputStream()
        val deviceToHostIn = PipedInputStream(deviceToHostOut, 4096)
        val hostToDeviceOut = PipedOutputStream()
        val hostToDeviceIn = PipedInputStream(hostToDeviceOut, 4096)

        val stream = DevIpodOutDuplexStream(
            input = deviceToHostIn,
            output = hostToDeviceOut,
            closeHandle = Closeable {
                runCatching { deviceToHostIn.close() }
                runCatching { hostToDeviceOut.close() }
            },
            deviceLabel = "/dev/ipodout0-test",
        )
        try {
            // Send raw iAP2 detect sequence and verify it arrives intact on the peer side.
            val detect = byteArrayOf(0xFF.toByte(), 0x55, 0x02, 0x00, 0xEE.toByte(), 0x10)
            stream.send(detect)
            val receivedByPeer = ByteArray(detect.size)
            assertEquals(detect.size, hostToDeviceIn.read(receivedByPeer))
            assertArrayEquals(detect, receivedByPeer)

            // Timeout returns null when peer hasn't written anything yet.
            assertNull(stream.recv(maxBytes = 64, timeoutMillis = 40))

            // Peer writes a payload; verify partial slicing across two recv calls.
            val payload = byteArrayOf(0xFF.toByte(), 0x5A, 0x00, 0x10, 0x01, 0x02)
            deviceToHostOut.write(payload)
            deviceToHostOut.flush()

            val firstHalf = stream.recv(maxBytes = 2, timeoutMillis = 1_000)
            assertArrayEquals(byteArrayOf(0xFF.toByte(), 0x5A), firstHalf)
            val secondHalf = stream.recv(maxBytes = 16, timeoutMillis = 1_000)
            assertArrayEquals(byteArrayOf(0x00, 0x10, 0x01, 0x02), secondHalf)

            // Peer closes -> EOF returns empty ByteArray.
            deviceToHostOut.close()
            val eof = stream.recv(maxBytes = 16, timeoutMillis = 1_000)
            assertEquals(0, eof?.size)
        } finally {
            stream.close()
            runCatching { deviceToHostOut.close() }
            runCatching { hostToDeviceIn.close() }
        }
    }

    @Test
    fun close_unblocksReaderAndRejectsSubsequentSends() {
        val deviceToHostOut = PipedOutputStream()
        val deviceToHostIn = PipedInputStream(deviceToHostOut, 4096)
        val hostToDeviceOut = PipedOutputStream()
        val hostToDeviceIn = PipedInputStream(hostToDeviceOut, 4096)

        val stream = DevIpodOutDuplexStream(
            input = deviceToHostIn,
            output = hostToDeviceOut,
            closeHandle = Closeable {
                runCatching { deviceToHostIn.close() }
                runCatching { hostToDeviceOut.close() }
            },
            deviceLabel = "/dev/ipodout0-test",
        )
        try {
            // Start the reader by triggering a short poll timeout, then close.
            assertNull(stream.recv(maxBytes = 64, timeoutMillis = 20))
            stream.close()
            // Second close is idempotent.
            stream.close()

            var threw = false
            try {
                stream.send(byteArrayOf(0x01))
            } catch (_: IOException) {
                threw = true
            }
            assertTrue("send after close must throw IOException", threw)
            assertEquals(0, stream.recv(maxBytes = 16, timeoutMillis = 50)?.size)
        } finally {
            runCatching { deviceToHostOut.close() }
            runCatching { hostToDeviceIn.close() }
        }
    }

    @Test
    fun open_opensExistingFileViaParcelFileDescriptorAndThrowsOnMissingPath() {
        val fakeNode = temp.newFile("ipodout0")
        val stream = DevIpodOutDuplexStream.open(fakeNode.absolutePath)
        try {
            val payload = byteArrayOf(0xFF.toByte(), 0x55, 0x02, 0x00, 0xEE.toByte(), 0x10)
            stream.send(payload)
            assertArrayEquals(payload, fakeNode.readBytes())
        } finally {
            stream.close()
        }

        val missing = temp.root.resolve("does_not_exist_ipodout99")
        var failed = false
        try {
            DevIpodOutDuplexStream.open(missing.absolutePath)
        } catch (_: IOException) {
            failed = true
        }
        assertTrue("Opening a missing device node must throw IOException", failed)
    }

    @Test
    fun send_chunksWritesLargerThan4096BytesToMatchKernelIapBuffer() {
        val recordedChunkSizes = ArrayList<Int>()
        val written = ByteArrayOutputStream()
        val recordingOutput = object : OutputStream() {
            override fun write(b: Int) {
                recordedChunkSizes += 1
                written.write(b)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                recordedChunkSizes += len
                written.write(b, off, len)
            }
        }
        val stream = DevIpodOutDuplexStream(
            input = ByteArrayInputStream(ByteArray(0)),
            output = recordingOutput,
            closeHandle = Closeable {},
            deviceLabel = "/dev/ipodout0-chunk-test",
        )
        try {
            val largePayload = ByteArray(10_000) { ((it * 31 + 7) and 0xff).toByte() }
            stream.send(largePayload)

            assertEquals(listOf(4_096, 4_096, 1_808), recordedChunkSizes)
            assertArrayEquals(largePayload, written.toByteArray())

            recordedChunkSizes.clear()
            written.reset()
            val exactChunk = ByteArray(4_096) { (it and 0xff).toByte() }
            stream.send(exactChunk)
            assertEquals(listOf(4_096), recordedChunkSizes)
            assertArrayEquals(exactChunk, written.toByteArray())
        } finally {
            stream.close()
        }

        // Wired iAP2 link config caps maxLength at 4096 while wireless/tunnel remain at 65535.
        assertEquals(4_096, Iap2LinkChannel.WIRED_LINK_CONFIG.maxLength)
        assertEquals(Iap2LinkEngine.MAX_WIRE_FRAME_BYTES, Iap2LinkChannel.WIRELESS_LINK_CONFIG.maxLength)
        assertEquals(Iap2LinkEngine.MAX_WIRE_FRAME_BYTES, Iap2LinkChannel.TUNNEL_LINK_CONFIG.maxLength)
    }
}
