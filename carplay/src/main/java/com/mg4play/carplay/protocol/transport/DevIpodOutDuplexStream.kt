package com.mg4play.carplay.protocol.transport

import android.os.ParcelFileDescriptor
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/**
 * Full-duplex [BlockingDuplexByteStream] over MG4's native wired CarPlay iAP2 character device
 * (`/dev/ipodout0`, created by `g_iap_ncm` after USB role-switch to `carplay_allgo`).
 *
 * Uses a single `O_RDWR` [ParcelFileDescriptor] opened once (avoiding `-EBUSY` on exclusive USB
 * gadget drivers) wrapped in separate unbuffered [FileInputStream] and [FileOutputStream] instances
 * so blocking reads on the daemon reader thread never deadlock concurrent writes on the link
 * worker thread.
 */
class DevIpodOutDuplexStream internal constructor(
    private val input: InputStream,
    private val output: OutputStream,
    private val closeHandle: Closeable,
    private val deviceLabel: String = DEFAULT_DEVICE_PATH,
) : BlockingDuplexByteStream {

    private val lock = Object()
    private val sendLock = Object()
    private val pending = ArrayDeque<ByteArray>()
    private var pendingBytes = 0
    private var peerEnded = false
    private var closed = false
    private var handleCloseStarted = false
    private var failure: IOException? = null
    private val readerStarted = AtomicBoolean(false)

    private val reader = Thread(::readLoop, "mg4play-ipodout-reader").apply {
        isDaemon = true
    }

    override fun send(data: ByteArray) {
        synchronized(sendLock) {
            synchronized(lock) {
                failure?.let { throw it }
                if (closed) throw IOException("Wired iAP2 stream ($deviceLabel) is closed")
            }
            if (data.isEmpty()) return
            try {
                // MG4's usb_f_iap.ko (f_ipodg_write) allocates a 4096-byte req_in buffer and
                // silently truncates writes > 4096 while returning the original unclamped count.
                var offset = 0
                while (offset < data.size) {
                    val chunkLen = min(WRITE_CHUNK_BYTES, data.size - offset)
                    output.write(data, offset, chunkLen)
                    offset += chunkLen
                }
            } catch (io: IOException) {
                val labelled = IOException("$deviceLabel write failed: ${io.message}", io)
                fail(labelled)
                throw labelled
            }
            startReaderOnce()
        }
    }

    override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? {
        require(maxBytes > 0) { "maxBytes must be positive" }
        require(timeoutMillis >= 0) { "timeoutMillis must not be negative" }

        startReaderOnce()
        val deadlineNanos = deadlineAfter(timeoutMillis)
        synchronized(lock) {
            while (true) {
                takePendingLocked(maxBytes)?.let { return it }
                failure?.let { throw it }
                if (peerEnded || closed) return EMPTY

                val remainingNanos = deadlineNanos - System.nanoTime()
                if (remainingNanos <= 0) return null
                try {
                    lock.wait(
                        remainingNanos / NANOS_PER_MILLISECOND,
                        (remainingNanos % NANOS_PER_MILLISECOND).toInt(),
                    )
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                }
            }
        }
    }

    override fun close() {
        val firstClose = synchronized(lock) {
            if (closed) {
                false
            } else {
                closed = true
                lock.notifyAll()
                true
            }
        }
        if (!firstClose) return

        var closeFailure = closeHandleOnce()
        if (readerStarted.get() && Thread.currentThread() !== reader) {
            reader.interrupt()
            try {
                reader.join(CLOSE_JOIN_MILLIS)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                closeFailure = combine(
                    closeFailure,
                    IOException("Interrupted while closing $deviceLabel reader", interrupted),
                )
            }
            if (reader.isAlive) {
                closeFailure = combine(
                    closeFailure,
                    IOException("$deviceLabel reader did not stop after close"),
                )
            }
        }
        if (closeFailure != null) throw closeFailure
    }

    private fun readLoop() {
        var readFailure: IOException? = null
        try {
            while (true) {
                val readSize = synchronized(lock) {
                    while (!closed && failure == null && pendingBytes >= MAX_PENDING_BYTES) {
                        lock.wait()
                    }
                    if (closed || failure != null) return
                    min(READ_CHUNK_BYTES, MAX_PENDING_BYTES - pendingBytes)
                }

                val buffer = ByteArray(readSize)
                when (val count = input.read(buffer)) {
                    -1 -> {
                        synchronized(lock) {
                            peerEnded = true
                            lock.notifyAll()
                        }
                        return
                    }

                    0 -> Unit
                    else -> synchronized(lock) {
                        if (closed) return
                        pending.addLast(if (count == buffer.size) buffer else buffer.copyOf(count))
                        pendingBytes += count
                        lock.notifyAll()
                    }
                }
            }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            if (!isClosed()) {
                readFailure = IOException("$deviceLabel reader was interrupted", interrupted)
            }
        } catch (io: IOException) {
            if (!isClosed()) readFailure = IOException("$deviceLabel read failed: ${io.message}", io)
        } catch (err: Throwable) {
            readFailure = IOException("$deviceLabel reader failed", err)
            if (err is Error) throw err
        } finally {
            readFailure?.let(::fail)
            val closeFailure = closeHandleOnce()
            if (readFailure == null && closeFailure != null && !isClosed() && !endedCleanly()) {
                fail(closeFailure)
            }
        }
    }

    private fun startReaderOnce() {
        if (readerStarted.compareAndSet(false, true)) reader.start()
    }

    private fun takePendingLocked(maxBytes: Int): ByteArray? {
        val chunk = pending.pollFirst() ?: return null
        pendingBytes -= chunk.size
        if (chunk.size <= maxBytes) {
            lock.notifyAll()
            return chunk
        }

        val head = chunk.copyOf(maxBytes)
        val tail = chunk.copyOfRange(maxBytes, chunk.size)
        pending.addFirst(tail)
        pendingBytes += tail.size
        lock.notifyAll()
        return head
    }

    private fun fail(io: IOException) {
        synchronized(lock) {
            if (failure == null) failure = io
            lock.notifyAll()
        }
        closeHandleOnce()
    }

    private fun closeHandleOnce(): IOException? {
        synchronized(lock) {
            if (handleCloseStarted) return null
            handleCloseStarted = true
        }
        var firstFailure: IOException? = null
        // Close the primary ParcelFileDescriptor / closeHandle first so Android's
        // AsynchronousCloseMonitor wakes any thread blocked in input.read().
        try {
            closeHandle.close()
        } catch (err: Throwable) {
            if (err is Error) throw err
            firstFailure = IOException("Could not close $deviceLabel", err)
        }
        runCatching { input.close() }
        runCatching { output.close() }
        return firstFailure
    }

    private fun isClosed(): Boolean = synchronized(lock) { closed }

    private fun endedCleanly(): Boolean = synchronized(lock) { closed || peerEnded }

    private fun deadlineAfter(timeoutMillis: Long): Long {
        val now = System.nanoTime()
        val delta = timeoutMillis * NANOS_PER_MILLISECOND
        return if (Long.MAX_VALUE - now < delta) Long.MAX_VALUE else now + delta
    }

    private fun combine(first: IOException?, second: IOException): IOException {
        if (first == null) return second
        if (first !== second) first.addSuppressed(second)
        return first
    }

    companion object {
        const val DEFAULT_DEVICE_PATH = "/dev/ipodout0"
        internal const val WRITE_CHUNK_BYTES = 4_096

        private const val READ_CHUNK_BYTES = 8_192
        private const val MAX_PENDING_BYTES = 65_536
        private const val CLOSE_JOIN_MILLIS = 1_000L
        private const val NANOS_PER_MILLISECOND = 1_000_000L
        private val EMPTY = ByteArray(0)

        @Throws(IOException::class)
        fun open(path: String = DEFAULT_DEVICE_PATH): DevIpodOutDuplexStream {
            val file = File(path)
            if (!file.exists()) {
                throw FileNotFoundException("Wired iAP2 device node does not exist: $path")
            }
            val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE)
            return try {
                val fd = pfd.fileDescriptor
                DevIpodOutDuplexStream(
                    input = FileInputStream(fd),
                    output = FileOutputStream(fd),
                    closeHandle = pfd,
                    deviceLabel = path,
                )
            } catch (err: Throwable) {
                runCatching { pfd.close() }
                throw err
            }
        }
    }
}
