package com.mg4play.carplay.protocol.iap2.filetransfer

import com.mg4play.carplay.protocol.transport.Iap2LinkConfig
import com.mg4play.carplay.protocol.transport.Iap2LinkEngine
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Iap2FileTransferReceiverTest {
    private val directExecutor = Executor { it.run() }

    @Test
    fun singlePacketTransfer_repliesStartAndSuccessAndDeliversExactBytes() {
        val sent = ArrayList<ByteArray>()
        val completed = ArrayList<Pair<Int, ByteArray>>()
        val receiver = Iap2FileTransferReceiver(
            sendPacket = { sent += it; true },
            onFileCompleted = { id, data -> completed += id to data },
            callbackExecutor = directExecutor,
        )

        val payload = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x11, 0x22, 0x33, 0xFF.toByte(), 0xD9.toByte())
        receiver.onPacket(setupPacket(id = 7, size = payload.size.toLong()))
        assertEquals(1, sent.size)
        assertArrayEquals(byteArrayOf(7, Iap2FileTransferReceiver.TYPE_START.toByte()), sent[0])

        receiver.onPacket(dataPacket(id = 7, type = Iap2FileTransferReceiver.TYPE_FIRST_AND_ONLY_DATA, data = payload))
        assertEquals(2, sent.size)
        assertArrayEquals(byteArrayOf(7, Iap2FileTransferReceiver.TYPE_SUCCESS.toByte()), sent[1])
        assertEquals(1, completed.size)
        assertEquals(7, completed[0].first)
        assertArrayEquals(payload, completed[0].second)
    }

    @Test
    fun multiChunkTransfer_reassemblesFirstDataMiddleDataAndLastData() {
        val sent = ArrayList<ByteArray>()
        val completed = ArrayList<Pair<Int, ByteArray>>()
        val receiver = Iap2FileTransferReceiver(
            sendPacket = { sent += it; true },
            onFileCompleted = { id, data -> completed += id to data },
            callbackExecutor = directExecutor,
        )

        val chunk1 = byteArrayOf(1, 2, 3, 4)
        val chunk2 = byteArrayOf(5, 6, 7)
        val chunk3 = byteArrayOf(8, 9, 10, 11, 12)
        val expected = chunk1 + chunk2 + chunk3

        receiver.onPacket(setupPacket(id = 3, size = expected.size.toLong()))
        receiver.onPacket(dataPacket(id = 3, type = Iap2FileTransferReceiver.TYPE_FIRST_DATA, data = chunk1))
        receiver.onPacket(byteArrayOf(3, Iap2FileTransferReceiver.TYPE_PAUSE.toByte())) // Pause keeps buffer intact.
        receiver.onPacket(dataPacket(id = 3, type = Iap2FileTransferReceiver.TYPE_DATA, data = chunk2))
        receiver.onPacket(dataPacket(id = 3, type = Iap2FileTransferReceiver.TYPE_LAST_DATA, data = chunk3))

        assertEquals(2, sent.size)
        assertArrayEquals(byteArrayOf(3, Iap2FileTransferReceiver.TYPE_START.toByte()), sent[0])
        assertArrayEquals(byteArrayOf(3, Iap2FileTransferReceiver.TYPE_SUCCESS.toByte()), sent[1])
        assertEquals(1, completed.size)
        assertEquals(3, completed[0].first)
        assertArrayEquals(expected, completed[0].second)
    }

    @Test
    fun sizeMismatchOnLastData_sendsFailureAndDoesNotComplete() {
        val sent = ArrayList<ByteArray>()
        val completed = ArrayList<Pair<Int, ByteArray>>()
        val receiver = Iap2FileTransferReceiver(
            sendPacket = { sent += it; true },
            onFileCompleted = { id, data -> completed += id to data },
            callbackExecutor = directExecutor,
        )

        receiver.onPacket(setupPacket(id = 12, size = 10L))
        receiver.onPacket(
            dataPacket(
                id = 12,
                type = Iap2FileTransferReceiver.TYPE_FIRST_AND_ONLY_DATA,
                data = byteArrayOf(1, 2, 3, 4), // Too short!
            ),
        )

        assertEquals(2, sent.size)
        assertArrayEquals(byteArrayOf(12, Iap2FileTransferReceiver.TYPE_START.toByte()), sent[0])
        assertArrayEquals(byteArrayOf(12, Iap2FileTransferReceiver.TYPE_FAILURE.toByte()), sent[1])
        assertTrue(completed.isEmpty())
    }

    @Test
    fun dataExceedingExpectedSize_sendsFailureAndDropsTransfer() {
        val sent = ArrayList<ByteArray>()
        val completed = ArrayList<Pair<Int, ByteArray>>()
        val receiver = Iap2FileTransferReceiver(
            sendPacket = { sent += it; true },
            onFileCompleted = { id, data -> completed += id to data },
            callbackExecutor = directExecutor,
        )

        receiver.onPacket(setupPacket(id = 4, size = 4L))
        receiver.onPacket(dataPacket(id = 4, type = Iap2FileTransferReceiver.TYPE_FIRST_DATA, data = byteArrayOf(1, 2, 3)))
        receiver.onPacket(dataPacket(id = 4, type = Iap2FileTransferReceiver.TYPE_LAST_DATA, data = byteArrayOf(4, 5)))

        assertEquals(2, sent.size)
        assertArrayEquals(byteArrayOf(4, Iap2FileTransferReceiver.TYPE_FAILURE.toByte()), sent[1])
        assertTrue(completed.isEmpty())
    }

    @Test
    fun zeroSizeSetup_cancelsTransferAndCallsOnFileCleared() {
        val sent = ArrayList<ByteArray>()
        val cleared = ArrayList<Int>()
        val completed = ArrayList<Pair<Int, ByteArray>>()
        val receiver = Iap2FileTransferReceiver(
            sendPacket = { sent += it; true },
            onFileCompleted = { id, data -> completed += id to data },
            onFileCleared = { id -> cleared += id },
            callbackExecutor = directExecutor,
        )

        receiver.onPacket(setupPacket(id = 9, size = 6L))
        receiver.onPacket(setupPacket(id = 9, size = 0L))
        // Subsequent data for the cleared ID must be ignored.
        receiver.onPacket(dataPacket(id = 9, type = Iap2FileTransferReceiver.TYPE_FIRST_AND_ONLY_DATA, data = ByteArray(6)))

        assertEquals(listOf(9), cleared)
        assertEquals(2, sent.size)
        assertArrayEquals(byteArrayOf(9, Iap2FileTransferReceiver.TYPE_START.toByte()), sent[0])
        assertArrayEquals(byteArrayOf(9, Iap2FileTransferReceiver.TYPE_CANCEL.toByte()), sent[1])
        assertTrue(completed.isEmpty())
    }

    @Test
    fun oversizeAndNegativeU64Setup_rejectsWithCancel() {
        val sent = ArrayList<ByteArray>()
        val cleared = ArrayList<Int>()
        val receiver = Iap2FileTransferReceiver(
            sendPacket = { sent += it; true },
            maxFileBytes = 128,
            onFileCompleted = { _, _ -> },
            onFileCleared = { cleared += it },
            callbackExecutor = directExecutor,
        )

        receiver.onPacket(setupPacket(id = 1, size = 129L))
        receiver.onPacket(setupPacket(id = 2, size = -1L)) // Unsigned 0xFFFF_FFFF_FFFF_FFFF

        assertEquals(2, sent.size)
        assertArrayEquals(byteArrayOf(1, Iap2FileTransferReceiver.TYPE_CANCEL.toByte()), sent[0])
        assertArrayEquals(byteArrayOf(2, Iap2FileTransferReceiver.TYPE_CANCEL.toByte()), sent[1])
        assertTrue(cleared.isEmpty())
    }

    @Test
    fun concurrentTransferIds_andEvictionAboveLimit_andReset() {
        val sent = ArrayList<ByteArray>()
        val completed = LinkedHashMap<Int, ByteArray>()
        val receiver = Iap2FileTransferReceiver(
            sendPacket = { sent += it; true },
            onFileCompleted = { id, data -> completed[id] = data },
            callbackExecutor = directExecutor,
        )

        // Two concurrent interleaved transfers complete independently.
        receiver.onPacket(setupPacket(id = 10, size = 4L))
        receiver.onPacket(setupPacket(id = 20, size = 4L))
        receiver.onPacket(dataPacket(id = 20, type = Iap2FileTransferReceiver.TYPE_FIRST_DATA, data = byteArrayOf(20, 21)))
        receiver.onPacket(dataPacket(id = 10, type = Iap2FileTransferReceiver.TYPE_FIRST_DATA, data = byteArrayOf(10, 11)))
        receiver.onPacket(dataPacket(id = 20, type = Iap2FileTransferReceiver.TYPE_LAST_DATA, data = byteArrayOf(22, 23)))
        receiver.onPacket(dataPacket(id = 10, type = Iap2FileTransferReceiver.TYPE_LAST_DATA, data = byteArrayOf(12, 13)))

        assertArrayEquals(byteArrayOf(10, 11, 12, 13), completed[10])
        assertArrayEquals(byteArrayOf(20, 21, 22, 23), completed[20])

        // Exceeding MAX_ACTIVE_TRANSFERS evicts the oldest ID with Cancel.
        sent.clear()
        for (id in 1..Iap2FileTransferReceiver.MAX_ACTIVE_TRANSFERS) {
            receiver.onPacket(setupPacket(id = id, size = 2L))
        }
        receiver.onPacket(setupPacket(id = 99, size = 2L))
        assertTrue(
            sent.any { it.contentEquals(byteArrayOf(1, Iap2FileTransferReceiver.TYPE_CANCEL.toByte())) },
        )
        assertTrue(
            sent.any { it.contentEquals(byteArrayOf(99, Iap2FileTransferReceiver.TYPE_START.toByte())) },
        )

        // reset() clears pending transfers so later chunks are ignored.
        completed.clear()
        receiver.reset()
        receiver.onPacket(dataPacket(id = 99, type = Iap2FileTransferReceiver.TYPE_FIRST_AND_ONLY_DATA, data = byteArrayOf(1, 2)))
        assertTrue(completed.isEmpty())
    }

    @Test
    fun iap2LinkEngine_session12RoundTrip_deliversFileTransferEventsAndReplies() {
        val accessory = Iap2LinkEngine(Iap2LinkConfig(maxOutgoing = 4, controlSessionVersion = 2))
        val phone = Iap2LinkEngine(Iap2LinkConfig(maxOutgoing = 4, controlSessionVersion = 2))

        accessory.start(wiredInitiator = true, nowMillis = 0L)
        phone.start(wiredInitiator = false, nowMillis = 0L)

        var now = 10L
        repeat(6) {
            val toPhone = accessory.takeOutput()
            val toAccessory = phone.takeOutput()
            if (toPhone.isNotEmpty()) phone.feed(toPhone, now)
            if (toAccessory.isNotEmpty()) accessory.feed(toAccessory, now)
            now += 10L
        }
        assertEquals(Iap2LinkEngine.State.NORMAL, accessory.state())
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state())
        assertTrue(accessory.writable())
        assertTrue(phone.writable())

        // Drain initial Writable events.
        drainEvents(accessory)
        drainEvents(phone)

        val completed = ArrayList<Pair<Int, ByteArray>>()
        val started = ArrayList<Int>()
        val receiver = Iap2FileTransferReceiver(
            sendPacket = { reply ->
                accessory.sendFileTransfer(reply, now)
                true
            },
            onFileCompleted = { id, data -> completed += id to data },
            onFileStarted = { id -> started += id },
            callbackExecutor = directExecutor,
        )

        val artwork = ByteArray(64) { (it * 7 + 3).toByte() }
        val transferId = 0x2A

        // 1. Phone sends Setup on session 12 -> accessory emits Event.FileTransfer -> replies Start on session 12.
        phone.sendFileTransfer(setupPacket(transferId, artwork.size.toLong()), now)
        accessory.feed(phone.takeOutput(), now)
        val accessorySetupEvents = drainEvents(accessory).filterIsInstance<Iap2LinkEngine.Event.FileTransfer>()
        assertEquals(1, accessorySetupEvents.size)
        receiver.onPacket(accessorySetupEvents[0].bytes)
        assertEquals(listOf(transferId), started)

        phone.feed(accessory.takeOutput(), now + 10L)
        val phoneStartEvents = drainEvents(phone).filterIsInstance<Iap2LinkEngine.Event.FileTransfer>()
        assertEquals(1, phoneStartEvents.size)
        assertArrayEquals(
            byteArrayOf(transferId.toByte(), Iap2FileTransferReceiver.TYPE_START.toByte()),
            phoneStartEvents[0].bytes,
        )

        // 2. Phone sends FirstAndOnlyData on session 12 -> accessory completes artwork and replies Success.
        now += 20L
        phone.sendFileTransfer(
            dataPacket(transferId, Iap2FileTransferReceiver.TYPE_FIRST_AND_ONLY_DATA, artwork),
            now,
        )
        accessory.feed(phone.takeOutput(), now)
        val accessoryDataEvents = drainEvents(accessory).filterIsInstance<Iap2LinkEngine.Event.FileTransfer>()
        assertEquals(1, accessoryDataEvents.size)
        receiver.onPacket(accessoryDataEvents[0].bytes)

        assertEquals(1, completed.size)
        assertEquals(transferId, completed[0].first)
        assertArrayEquals(artwork, completed[0].second)

        phone.feed(accessory.takeOutput(), now + 10L)
        val phoneSuccessEvents = drainEvents(phone).filterIsInstance<Iap2LinkEngine.Event.FileTransfer>()
        assertEquals(1, phoneSuccessEvents.size)
        assertArrayEquals(
            byteArrayOf(transferId.toByte(), Iap2FileTransferReceiver.TYPE_SUCCESS.toByte()),
            phoneSuccessEvents[0].bytes,
        )
    }

    @Test
    fun defaultExecutor_offloadsCallbacksOffCallerThreadAfterSendingSuccess() {
        val successSent = AtomicBoolean(false)
        val successAlreadySentDuringCallback = AtomicBoolean(false)
        val callbackThreadName = AtomicReference<String>()
        val completedLatch = CountDownLatch(1)
        val clearedThreadName = AtomicReference<String>()
        val clearedLatch = CountDownLatch(1)
        val callerThreadName = Thread.currentThread().name

        val receiver = Iap2FileTransferReceiver(
            sendPacket = { pkt ->
                if (pkt.size >= 2 && (pkt[1].toInt() and 0xff) == Iap2FileTransferReceiver.TYPE_SUCCESS) {
                    successSent.set(true)
                }
                true
            },
            onFileCompleted = { _, _ ->
                callbackThreadName.set(Thread.currentThread().name)
                successAlreadySentDuringCallback.set(successSent.get())
                completedLatch.countDown()
            },
            onFileCleared = { _ ->
                clearedThreadName.set(Thread.currentThread().name)
                clearedLatch.countDown()
            },
        )

        val payload = byteArrayOf(1, 2, 3, 4)
        receiver.onPacket(setupPacket(id = 5, size = payload.size.toLong()))
        receiver.onPacket(dataPacket(id = 5, type = Iap2FileTransferReceiver.TYPE_FIRST_AND_ONLY_DATA, data = payload))
        assertTrue("TYPE_SUCCESS must be sent synchronously before returning", successSent.get())
        assertTrue("onFileCompleted must run on background executor", completedLatch.await(2, TimeUnit.SECONDS))
        assertTrue("TYPE_SUCCESS must be sent before onFileCompleted runs", successAlreadySentDuringCallback.get())
        assertNotEquals(callerThreadName, callbackThreadName.get())
        assertEquals(Iap2FileTransferReceiver.CALLBACK_THREAD_NAME, callbackThreadName.get())

        receiver.onPacket(setupPacket(id = 6, size = 0L))
        assertTrue("onFileCleared must run on background executor", clearedLatch.await(2, TimeUnit.SECONDS))
        assertNotEquals(callerThreadName, clearedThreadName.get())
        assertEquals(Iap2FileTransferReceiver.CALLBACK_THREAD_NAME, clearedThreadName.get())
    }

    @Test
    fun failedStartSend_removesPendingTransferAndIgnoresSubsequentData() {
        val sent = ArrayList<ByteArray>()
        val started = ArrayList<Int>()
        val completed = ArrayList<Pair<Int, ByteArray>>()
        val receiver = Iap2FileTransferReceiver(
            sendPacket = { pkt ->
                sent += pkt
                (pkt[1].toInt() and 0xff) != Iap2FileTransferReceiver.TYPE_START
            },
            onFileCompleted = { id, data -> completed += id to data },
            onFileStarted = { started += it },
            callbackExecutor = directExecutor,
        )

        receiver.onPacket(setupPacket(id = 11, size = 4L))
        assertEquals(1, sent.size)
        assertArrayEquals(byteArrayOf(11, Iap2FileTransferReceiver.TYPE_START.toByte()), sent[0])
        assertTrue("onFileStarted must not fire when TYPE_START send fails", started.isEmpty())

        // Subsequent data chunks for id=11 must be ignored because pending[11] was removed.
        receiver.onPacket(
            dataPacket(id = 11, type = Iap2FileTransferReceiver.TYPE_FIRST_AND_ONLY_DATA, data = byteArrayOf(1, 2, 3, 4)),
        )
        assertEquals("No TYPE_SUCCESS/TYPE_FAILURE should be sent for evicted transfer", 1, sent.size)
        assertFalse(completed.isNotEmpty())
    }

    private fun drainEvents(engine: Iap2LinkEngine): List<Iap2LinkEngine.Event> {
        val out = ArrayList<Iap2LinkEngine.Event>()
        while (true) {
            out += engine.pollEvent() ?: break
        }
        return out
    }

    private fun setupPacket(id: Int, size: Long): ByteArray {
        val packet = ByteArray(10)
        packet[0] = id.toByte()
        packet[1] = Iap2FileTransferReceiver.TYPE_SETUP.toByte()
        for (i in 0 until 8) {
            packet[2 + i] = (size ushr ((7 - i) * 8)).toByte()
        }
        return packet
    }

    private fun dataPacket(id: Int, type: Int, data: ByteArray): ByteArray {
        val packet = ByteArray(2 + data.size)
        packet[0] = id.toByte()
        packet[1] = type.toByte()
        data.copyInto(packet, 2)
        return packet
    }
}
