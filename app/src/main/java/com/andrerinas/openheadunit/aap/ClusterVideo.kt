package com.andrerinas.openheadunit.aap

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import com.andrerinas.openheadunit.utils.AppLog
import java.nio.ByteBuffer

/**
 * The cluster display's stream (#77): the reduced map and guidance Android Auto draws for a car's
 * instrument cluster, decoded and copied into the tile another app lends ([ProjectionTileService],
 * [ClusterBlit]), or into nothing while no tile is lent so the stream stays current.
 *
 * The phone draws the tile's exact size inside a larger codec frame ([ClusterGeometry]); only that
 * area reaches the tile, pixel for pixel.
 *
 * Fed on the poll thread with the cluster channel's messages, reassembled as the main stream is
 * ([VideoFragmentAssembler]); frames are rendered by an output thread as they come.
 */
object ClusterVideo {
    private const val MAX_FRAME_BYTES = 2 * 1024 * 1024
    private const val TIMEOUT_US = 10_000L

    private val lock = Any()
    private val assembler = VideoFragmentAssembler()
    private val frame = ByteBuffer.allocate(MAX_FRAME_BYTES)

    private var codec: MediaCodec? = null
    private var outputThread: Thread? = null
    @Volatile private var running = false
    private var width = 0
    private var height = 0
    private var tile: Surface? = null
    private var idleTexture: SurfaceTexture? = null
    private var idleSurface: Surface? = null
    @Volatile private var shownOnTile = false
    /** The phone's last codec configuration (SPS/PPS): a restarted decoder needs it before any frame. */
    private var codecConfig: ByteArray? = null
    /** The frame being assembled is a codec configuration (media indication, no timestamp). */
    private var assemblingConfig = false
    private var failures = 0
    private var retryAfterMs = 0L
    /** Hardware first; after a failure, Android's software decoder. */
    private var useSoftware = false

    /** Told when the stream starts running (outside the lock), so the tile moves to it. */
    @Volatile var onRunning: (() -> Unit)? = null

    /** Told when the cluster picture starts or stops showing on the tile. */
    @Volatile var listener: ((showing: Boolean) -> Unit)? = null

    /** The stream is running this session: the tile should show it rather than the main screen. */
    val active: Boolean get() = running

    /** The stream has run this session: stopped, it is coming back (a decoder restart). */
    @Volatile var ranThisSession = false
        private set

    /** The layout the cluster display was declared with, set at each service discovery. */
    fun declared(layout: ClusterGeometry.Layout) = synchronized(lock) {
        width = layout.codecWidth
        height = layout.codecHeight
        this.layout = layout
    }

    private var layout: ClusterGeometry.Layout? = null
    /** Copies the phone's picture out of the codec frame into the tile, while a tile is lent. */
    private var blit: ClusterBlit? = null

    /** The size of the picture the phone draws this session (what the tile gets), or null. */
    val picture: Pair<Int, Int>? get() = synchronized(lock) { layout?.let { it.contentWidth to it.contentHeight } }

    /** Lends the tile's surface, or takes it back with null. Synchronous, as for the main stream. */
    fun setTile(surface: Surface?) = synchronized(lock) {
        if (surface === tile) return@synchronized
        tile = surface
        shownOnTile = false
        val old = blit
        blit = null
        val current = codec
        if (current != null) {
            try {
                current.setOutputSurface(output())
            } catch (e: Exception) {
                AppLog.w("ClusterVideo: could not move the output (${e.message})")
            }
        }
        // After the decoder left it: once this returns, nothing draws on the old tile.
        old?.release()
        if (surface == null) listener?.invoke(false)
    }

    /** Under the lock: where the decoder renders, the tile through its copy, or nothing. */
    private fun output(): Surface {
        val target = tile
        if (target != null && blit == null) blit = newBlit(target)
        return blit?.input ?: idle()
    }

    private fun newBlit(surface: Surface): ClusterBlit? {
        val l = layout ?: return null
        val created = ClusterBlit(surface, l.codecWidth, l.codecHeight, l.left, l.top, l.contentWidth, l.contentHeight) {
            if (!shownOnTile) {
                shownOnTile = true
                ClusterLog.i("first picture on the tile: ${l.contentWidth}x${l.contentHeight} from ${l.left},${l.top} " +
                    "of ${l.codecWidth}x${l.codecHeight}")
                listener?.invoke(true)
            }
        }
        return if (created.start() != null) created else {
            created.release()
            AppLog.w("ClusterVideo: could not set up the copy to the tile")
            null
        }
    }

    /** One message of the cluster channel carrying video (codec config, frame or fragment). */
    fun process(message: AapMessage) {
        val buf = message.data
        val len = message.size
        val decision = assembler.onMessage(
            message.flags.toInt(),
            startsAt(buf, VideoFragmentAssembler.OFFSET_TIMESTAMP_INDICATION, len),
            startsAt(buf, VideoFragmentAssembler.OFFSET_MEDIA_INDICATION, len),
        )
        when (val action = decision.action) {
            is VideoFragmentAssembler.Action.DecodeWhole -> {
                frame.clear()
                decode(buf, action.payloadOffset, len - action.payloadOffset,
                    action.payloadOffset == VideoFragmentAssembler.OFFSET_MEDIA_INDICATION)
            }
            is VideoFragmentAssembler.Action.BeginAssembly -> {
                frame.clear()
                assemblingConfig = action.payloadOffset == VideoFragmentAssembler.OFFSET_MEDIA_INDICATION
                put(buf, action.payloadOffset, len - action.payloadOffset)
            }
            VideoFragmentAssembler.Action.Append -> put(buf, 0, len)
            VideoFragmentAssembler.Action.AppendAndDecode -> {
                if (put(buf, 0, len)) decode(frame.array(), 0, frame.position(), assemblingConfig)
                frame.clear()
            }
            is VideoFragmentAssembler.Action.Discard -> Unit
        }
    }

    private fun put(buf: ByteArray, offset: Int, length: Int): Boolean {
        if (length < 0 || frame.remaining() < length) {
            frame.clear()
            assembler.onOverflow()
            return false
        }
        frame.put(buf, offset, length)
        return true
    }

    private fun decode(buf: ByteArray, offset: Int, length: Int, config: Boolean) = synchronized(lock) {
        if (length <= 0) return@synchronized
        if (config) codecConfig = buf.copyOfRange(offset, offset + length)
        val current = codec ?: start() ?: return@synchronized
        try {
            queue(current, buf, offset, length, config)
        } catch (e: Exception) {
            val detail = (e as? MediaCodec.CodecException)?.diagnosticInfo ?: e.message
            failures++
            useSoftware = true
            retryAfterMs = android.os.SystemClock.elapsedRealtime() + RETRY_MS
            AppLog.w("ClusterVideo: decode failed (${e.javaClass.simpleName}: $detail), failure $failures, " +
                "next try with the software decoder")
            stopLocked(keepState = true)
        }
    }

    private fun queue(current: MediaCodec, buf: ByteArray, offset: Int, length: Int, config: Boolean) {
        val index = current.dequeueInputBuffer(TIMEOUT_US)
        if (index < 0) return
        val input = current.getInputBuffer(index) ?: return
        input.clear()
        val size = length.coerceAtMost(input.capacity())
        input.put(buf, offset, size)
        current.queueInputBuffer(index, 0, size, System.nanoTime() / 1000,
            if (config) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0)
    }

    /** Under the lock: a decoder for the declared size, onto the tile or into nothing. */
    private fun start(): MediaCodec? {
        if (width <= 0 || height <= 0) return null
        if (failures >= MAX_FAILURES) return null
        if (android.os.SystemClock.elapsedRealtime() < retryAfterMs) return null
        var created: MediaCodec? = null
        return try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            created = if (useSoftware) MediaCodec.createByCodecName(SOFTWARE_AVC)
                else MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            created.configure(format, output(), null, 0)
            created.start()
            codec = created
            running = true
            ranThisSession = true
            outputThread = Thread({ drain(created) }, "cluster-video").apply { start() }
            AppLog.i("ClusterVideo: decoder ${created.name} started ${width}x$height (#77)")
            // The configuration first, or the decoder fails on the first frame.
            codecConfig?.let { runCatching { queue(created, it, 0, it.size, true) } }
            Thread { onRunning?.invoke() }.start()
            created
        } catch (e: Exception) {
            runCatching { created?.release() }
            failures++
            retryAfterMs = android.os.SystemClock.elapsedRealtime() + RETRY_MS
            useSoftware = !useSoftware
            AppLog.w("ClusterVideo: could not start a decoder (${e.javaClass.simpleName}: ${e.message}), " +
                "failure $failures" + if (failures >= MAX_FAILURES) ", giving up for this session" else "")
            null
        }
    }

    private fun drain(owner: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running && codec === owner) {
            val index = try { owner.dequeueOutputBuffer(info, TIMEOUT_US) } catch (e: Exception) { break }
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val format = runCatching { owner.outputFormat }.getOrNull()
                ClusterLog.i("decoder output ${format?.getInteger(MediaFormat.KEY_WIDTH)}x${format?.getInteger(MediaFormat.KEY_HEIGHT)}")
                continue
            }
            if (index < 0) continue
            // Rendered into the copy's texture (or nothing): the copy tells when the tile shows it.
            runCatching { owner.releaseOutputBuffer(index, true) }
        }
    }

    /**
     * Test, from adb ([com.andrerinas.openheadunit.app.AdbVideoTestReceiver]): the next decoded
     * frame, whole, saved as a PNG in the app's external files (cluster/frame-N.png), to see where
     * the phone drew inside the codec frame. The tile, if any, gets the stream back right after.
     */
    fun grab(context: android.content.Context) = synchronized(lock) {
        val current = codec
        if (current == null || width <= 0 || height <= 0) {
            ClusterLog.i("grab: no cluster stream")
            return@synchronized
        }
        val dir = context.getExternalFilesDir("cluster") ?: return@synchronized
        val file = java.io.File(dir, "frame-${System.currentTimeMillis()}.png")
        val w = width
        val h = height
        lateinit var grabber: ClusterFrameGrab
        var restored = false
        val restore = Runnable {
            synchronized(lock) {
                if (restored) return@synchronized
                restored = true
                val c = codec
                if (c != null) runCatching { c.setOutputSurface(output()) }
            }
            grabber.release()
        }
        grabber = ClusterFrameGrab(w, h, file) { ok ->
            ClusterLog.i("grab: ${if (ok) "saved ${file.absolutePath}" else "failed"} (${w}x$h)")
            android.os.Handler(android.os.Looper.getMainLooper()).post(restore)
        }
        val input = grabber.start()
        if (input == null) {
            ClusterLog.i("grab: could not set up")
            grabber.release()
            return@synchronized
        }
        try {
            current.setOutputSurface(input)
        } catch (e: Exception) {
            ClusterLog.i("grab: could not move the output (${e.message})")
            grabber.release()
            return@synchronized
        }
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(restore, 4_000L)
    }

    private const val RETRY_MS = 2_000L
    private const val MAX_FAILURES = 5
    private const val SOFTWARE_AVC = "OMX.google.h264.decoder"

    private fun idle(): Surface = idleSurface ?: SurfaceTexture(0).let { texture ->
        texture.setDefaultBufferSize(width.coerceAtLeast(1), height.coerceAtLeast(1))
        idleTexture = texture
        Surface(texture).also { idleSurface = it }
    }

    /** The session ended: the decoder goes, the tile is kept for the next session. */
    fun stop() = synchronized(lock) {
        stopLocked(keepState = false)
        ranThisSession = false
        failures = 0
        retryAfterMs = 0L
        useSoftware = false
        codecConfig = null
    }

    private fun stopLocked(keepState: Boolean) {
        val current = codec
        if (current == null) {
            releaseIdle()
            return
        }
        running = false
        codec = null
        assembler.reset()
        frame.clear()
        runCatching { outputThread?.join(200) }
        outputThread = null
        runCatching { current.stop() }
        runCatching { current.release() }
        // The next session may declare another layout: its copy is made then, for the tile kept.
        blit?.release()
        blit = null
        releaseIdle()
        shownOnTile = false
        listener?.invoke(false)
        AppLog.i("ClusterVideo: decoder stopped")
    }

    /** A fresh surface for the next decoder: one a released codec was connected to is refused (-19). */
    private fun releaseIdle() {
        runCatching { idleSurface?.release() }
        runCatching { idleTexture?.release() }
        idleSurface = null
        idleTexture = null
    }

    private fun startsAt(buf: ByteArray, offset: Int, len: Int): Boolean {
        if (len < offset + 4) return false
        val three = buf[offset] == 0.toByte() && buf[offset + 1] == 0.toByte() && buf[offset + 2] == 1.toByte()
        val four = len >= offset + 5 && buf[offset] == 0.toByte() && buf[offset + 1] == 0.toByte() &&
            buf[offset + 2] == 0.toByte() && buf[offset + 3] == 1.toByte()
        return three || four
    }
}
