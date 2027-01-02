package com.mg4play.carplay.protocol.iap2.filetransfer

import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * Pure-JVM, thread-safe iAP2 File Transfer Session (session 12) receiver used for CarPlay
 * Now Playing album artwork transfers.
 *
 * Protocol packet format (session 12 payload):
 * - `[0]` transfer identifier (u8, `0..255`)
 * - `[1]` packet type bitmask:
 *   - `0x04` Setup (followed by 8-byte big-endian u64 total byte size)
 *   - `0x01` Start (accessory -> iPhone)
 *   - `0x02` Pause
 *   - `0x08` Cancel
 *   - `0x10` Success (accessory -> iPhone)
 *   - `0x20` Failure (accessory -> iPhone)
 *   - `0x80` FirstData / `0x00` Data / `0x40` LastData / `0xC0` FirstAndOnlyData
 * - `[2..]` raw payload bytes (for data packets)
 */
class Iap2FileTransferReceiver(
    private val sendPacket: (ByteArray) -> Boolean,
    private val maxFileBytes: Int = DEFAULT_MAX_FILE_BYTES,
    private val onFileCompleted: (transferId: Int, data: ByteArray) -> Unit,
    private val onFileCleared: (transferId: Int) -> Unit = {},
    private val onFileStarted: (transferId: Int) -> Unit = {},
    private val callbackExecutor: Executor = DEFAULT_CALLBACK_EXECUTOR,
) {
    private class PendingTransfer(
        val expectedSize: Int,
        val buffer: ByteArrayOutputStream,
    )

    private val pending = LinkedHashMap<Int, PendingTransfer>()

    init {
        require(maxFileBytes > 0) { "maxFileBytes must be positive" }
    }

    @Synchronized
    fun onPacket(payload: ByteArray) {
        if (payload.size < HEADER_BYTES) return
        val id = payload[0].toInt() and 0xff
        val type = payload[1].toInt() and 0xff

        when (type) {
            TYPE_SETUP -> handleSetup(id, payload)
            TYPE_CANCEL -> {
                pending.remove(id)
            }
            TYPE_PAUSE -> {
                // Keep active entry intact while the peer pauses sending chunks.
            }
            TYPE_FIRST_DATA,
            TYPE_DATA,
            TYPE_LAST_DATA,
            TYPE_FIRST_AND_ONLY_DATA,
            -> handleData(id, type, payload)
        }
    }

    @Synchronized
    fun reset() {
        pending.clear()
    }

    private fun handleSetup(id: Int, payload: ByteArray) {
        if (payload.size < SETUP_MIN_BYTES) return
        val size = readU64BigEndian(payload, HEADER_BYTES)
        if (size == 0L) {
            pending.remove(id)
            sendControlPacket(id, TYPE_CANCEL)
            dispatchCallback { onFileCleared(id) }
            return
        }
        if (size < 0L || size > maxFileBytes.toLong()) {
            pending.remove(id)
            sendControlPacket(id, TYPE_CANCEL)
            return
        }

        // Replacing an existing transfer for the same ID resets its buffer cleanly.
        pending.remove(id)
        while (pending.size >= MAX_ACTIVE_TRANSFERS) {
            val eldest = pending.entries.iterator().next()
            val evictedId = eldest.key
            pending.remove(evictedId)
            sendControlPacket(evictedId, TYPE_CANCEL)
        }

        val expectedSize = size.toInt()
        val initialCapacity = expectedSize.coerceAtMost(INITIAL_BUFFER_CAPACITY)
        pending[id] = PendingTransfer(
            expectedSize = expectedSize,
            buffer = ByteArrayOutputStream(initialCapacity),
        )
        if (!sendControlPacket(id, TYPE_START)) {
            pending.remove(id)
            return
        }
        dispatchCallback { onFileStarted(id) }
    }

    private fun handleData(id: Int, type: Int, payload: ByteArray) {
        val transfer = pending[id] ?: return
        if (type == TYPE_FIRST_DATA || type == TYPE_FIRST_AND_ONLY_DATA) {
            transfer.buffer.reset()
        }
        val chunkLen = payload.size - HEADER_BYTES
        val nextSize = transfer.buffer.size().toLong() + chunkLen.toLong()
        if (nextSize > maxFileBytes.toLong() || nextSize > transfer.expectedSize.toLong()) {
            pending.remove(id)
            sendControlPacket(id, TYPE_FAILURE)
            return
        }
        if (chunkLen > 0) {
            transfer.buffer.write(payload, HEADER_BYTES, chunkLen)
        }
        if (type == TYPE_LAST_DATA || type == TYPE_FIRST_AND_ONLY_DATA) {
            pending.remove(id)
            if (transfer.buffer.size() == transfer.expectedSize) {
                val completed = transfer.buffer.toByteArray()
                sendControlPacket(id, TYPE_SUCCESS)
                dispatchCallback { onFileCompleted(id, completed) }
            } else {
                sendControlPacket(id, TYPE_FAILURE)
            }
        }
    }

    private fun sendControlPacket(id: Int, type: Int): Boolean =
        sendPacket(byteArrayOf(id.toByte(), type.toByte()))

    private fun dispatchCallback(action: () -> Unit) {
        try {
            callbackExecutor.execute {
                runCatching { action() }
            }
        } catch (_: RejectedExecutionException) {
            // Ignore late callbacks if a custom executor was already shut down.
        }
    }

    companion object {
        const val DEFAULT_MAX_FILE_BYTES = 2 * 1024 * 1024
        const val MAX_ACTIVE_TRANSFERS = 8

        internal const val CALLBACK_THREAD_NAME = "mg4play-iap2-ft-cb"

        /**
         * Shared single-threaded daemon executor preserving strict FIFO callback order while
         * keeping artwork decoding / Binder IPC off the `mg4play-iap2-link` I/O thread without
         * leaking a thread per session.
         */
        val DEFAULT_CALLBACK_EXECUTOR: Executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, CALLBACK_THREAD_NAME).apply { isDaemon = true }
        }

        const val TYPE_DATA = 0x00
        const val TYPE_START = 0x01
        const val TYPE_PAUSE = 0x02
        const val TYPE_SETUP = 0x04
        const val TYPE_CANCEL = 0x08
        const val TYPE_SUCCESS = 0x10
        const val TYPE_FAILURE = 0x20
        const val TYPE_LAST_DATA = 0x40
        const val TYPE_FIRST_DATA = 0x80
        const val TYPE_FIRST_AND_ONLY_DATA = 0xC0

        private const val HEADER_BYTES = 2
        private const val SETUP_MIN_BYTES = 10
        private const val INITIAL_BUFFER_CAPACITY = 32 * 1024

        private fun readU64BigEndian(bytes: ByteArray, offset: Int): Long {
            var value = 0L
            for (index in 0 until 8) {
                value = (value shl 8) or (bytes[offset + index].toLong() and 0xffL)
            }
            return value
        }
    }
}
